package com.looseleaf.app.data.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.looseleaf.app.data.api.APIException
import com.looseleaf.app.data.local.AppDatabase
import com.looseleaf.app.utils.FormatUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/**
 * 离线优先发件箱后台同步工作器 (OutboxSyncWorker)
 * 严格遵从 docs/mobile.md §3.3 与 docs/ecosystem.md §7 离线优先规范，
 * 支持 entry (CREATE / UPDATE / DELETE)、media_entry (离线相纸上传与归档) 与 transaction
 *
 * 失败策略：
 * - 永久 4xx / 重试超限 → 事件进入 FAILED 态并保留，**不再静默删除**；
 * - 401 → 整个队列暂停，等待用户重新配对；
 * - 其余（网络、5xx、429）→ 退避重试。
 */
class OutboxSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        const val TAG = "OutboxSyncWorker"
        const val WORK_NAME = "com.looseleaf.outbox_sync"
        /** 删除宽限期专用的一次性延迟任务（与主同步任务互不覆盖） */
        const val GRACE_WORK_NAME = "com.looseleaf.outbox_sync_grace"
        /** 达到单次排空上限后的续排任务（独立链，避免 REPLACE 取消正在运行的自己） */
        const val CONTINUATION_WORK_NAME = "com.looseleaf.outbox_sync_continuation"
        const val MAX_RETRY = 10
        /** OPT-05：单批读取大小 */
        const val BATCH_SIZE = 50
        /** MOB-P1-51：单次运行最多排空几轮（防止异常情况下无限循环） */
        const val MAX_DRAIN_ROUNDS = 10

        /** MOB-P1-49：失败事件的保留天数（超过即清理） */
        const val DEAD_LETTER_RETENTION_DAYS = 7L

        /** 是否还有「本轮没试过、且不在删除宽限期」的待发事件。 */
        internal suspend fun hasUnattemptedPending(
            outboxDao: com.looseleaf.app.data.local.OutboxDao,
            attemptedEventIds: Set<String>
        ): Boolean {
            val remaining = if (attemptedEventIds.isEmpty()) {
                outboxDao.getPendingEventsBatch(1)
            } else {
                outboxDao.getPendingEventsBatchExcluding(1, attemptedEventIds.toList())
            }
            return remaining.any { !SyncManager.isDeleteWithinGracePeriod(it) }
        }

        /** 只有「本轮没有可重试失败、且仍有未尝试事件」时才续排；有失败交给退避重试。 */
        internal fun shouldScheduleContinuation(anyFailed: Boolean, hasUnattempted: Boolean): Boolean =
            !anyFailed && hasUnattempted
    }

    /**
     * 达到单次运行上限后预约下一轮排空。
     *
     * 用独立的 unique work + APPEND_OR_REPLACE：
     * - 不能复用主 WORK_NAME：主任务使用 KEEP，正在运行的自己会吞掉续排请求；
     * - 不能用 REPLACE：会把正在运行的自己取消掉；
     * - APPEND_OR_REPLACE 会在当前链尾追加，等本轮正常结束后再跑。
     */
    private fun scheduleContinuation() {
        val request = OneTimeWorkRequestBuilder<OutboxSyncWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            CONTINUATION_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    override suspend fun doWork(): Result {
        val syncManager = SyncManager.getInstance(applicationContext)
        return syncManager.outboxMutex.withLock {
            val database = AppDatabase.getInstance(applicationContext)
            val outboxDao = database.outboxDao()

            // P0-3：旧版本事件目标模型迁移（-1 哨兵 + 负数 server_target_id）。
            // Application 启动时已经跑过一次；Worker 再兜底一次，幂等。
            try {
                syncManager.repairLegacySimpleEntityTargets()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }

            // MOB-P1-49：每轮排空前先清理 7 天前的死信，避免发件箱无限膨胀
            try {
                val cutoff = java.time.LocalDateTime.now(FormatUtils.BeijingZone)
                    .minusDays(DEAD_LETTER_RETENTION_DAYS)
                    .let { FormatUtils.toBeijingIsoString(it) }
                val purged = outboxDao.purgeFailedEventsBefore(cutoff)
                if (purged > 0) Log.i(TAG, "Purged $purged dead-letter outbox events older than $DEAD_LETTER_RETENTION_DAYS days")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }

            // MOB-P1-51 配套：排空循环。
            // WorkManager 的 KEEP 策略意味着「运行期间新写入的事件」不会触发新任务，
            // 因此这里循环处理，直到发件箱真的空了为止（最多 MAX_DRAIN_ROUNDS 轮，
            // 防止异常情况下无限循环）。
            var anyFailed = false
            var round = 0
            // 本次运行已经尝试过的事件：失败的事件**不在同一轮里被反复重试**
            // （否则一次 WorkManager 运行就会把 retry_count 烧光、提前判死），
            // 它们要等下一次运行（带指数退避）。只有「运行期间新写入」的事件才会被继续处理。
            val attemptedEventIds = mutableSetOf<String>()

            while (round < MAX_DRAIN_ROUNDS) {
                // 接近 SQLite 变量上限（999）时收口本轮，交由下次带退避的运行重试
                if (attemptedEventIds.size >= 800) {
                    Log.w(TAG, "Attempted events cap reached (${attemptedEventIds.size}), stopping drain loop")
                    // 还有没试过的事件 → 续排；否则会等到下一次外部触发才继续。
                    if (shouldScheduleContinuation(
                            anyFailed,
                            hasUnattemptedPending(outboxDao, attemptedEventIds)
                        )
                    ) {
                        scheduleContinuation()
                    }
                    break
                }

                val batch = if (attemptedEventIds.isEmpty()) {
                    outboxDao.getPendingEventsBatch(BATCH_SIZE)
                } else {
                    outboxDao.getPendingEventsBatchExcluding(BATCH_SIZE, attemptedEventIds.toList())
                }

                // MOB-P2-47：宽限期内的删除事件**先不上传** ——
                // 删除刚发生时发件箱 Worker 可能正好被别的事件唤醒，
                // 那样 DELETE 会立刻送到服务端，纸签上的「撤销」就永远赶不上。
                val pendingEvents = batch.filterNot { SyncManager.isDeleteWithinGracePeriod(it) }

                if (pendingEvents.isEmpty()) {
                    val pendingCount = outboxDao.countPendingEvents()
                    if (pendingCount == 0) {
                        // P1-1：主库发件箱为空也必须继续往下走，
                        // 账本库 (looseleaf_ledger.db) 可能仍有待同步事件。
                        break
                    }
                    // 若剩下的全是「还在删除宽限期」的事件，必须再约一次延迟排空；
                    // 否则本次直接成功退出后，这些 DELETE 永远没有下一次机会。
                    val pendingDeletes = outboxDao.getPendingDeleteEvents()
                    if (pendingDeletes.any { SyncManager.isDeleteWithinGracePeriod(it) }) {
                        syncManager.scheduleGraceSync(SyncManager.DELETE_GRACE_PERIOD_MS + 250)
                    }
                    // 其余都是本轮已试过的事件 → 留给下一次运行（带退避）
                    break
                }

                attemptedEventIds += batch.map { it.eventId }

                Log.d(TAG, "Starting outbox flush for ${pendingEvents.size} pending events (round ${round + 1})")
                round++

            // MOB-P1-52：原先「单条失败即中止整队」——
            // 第 1 条事件遇到一次网络抖动，第 2..N 条全部被推迟，
            // 而 BackoffPolicy.EXPONENTIAL 从 30s 起跳（30→60→120…最长数小时）。
            // 用户明明有 9 张照片要传，却因第 1 条失败而全部延后。
            // 现在改为「逐条处理、失败不中断」，只有当**全部**事件都失败时才整体重试。
            for (event in pendingEvents) {
                try {
                    syncManager.processOutboxEvent(event, onPayloadSuperseded = {
                        // UPDATE 载荷在投递期间被 UI 编辑替换（竞态收口跳过回写）：
                        // 把本 eventId 移出已尝试集合，让下一轮 drain 立即按新载荷重发；
                        // 否则 KEEP 策略吞掉编辑时的 scheduleSync，事件要等到下次写入
                        // 或进程重启才被投递，其它端一直看到旧内容。
                        attemptedEventIds.remove(event.eventId)
                    })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val code = (e as? APIException)?.code
                    Log.w(TAG, "Failed syncing event ${event.eventId} (${event.entityType}/${event.action}): ${e.message}")

                    if (code == 401) {
                        // 凭据失效：继续跑只会让后续事件全部失败
                        return@withLock Result.failure()
                    }

                    val isPermanentClientError = code != null && code in 400..499 && code != 429
                    val exhausted = event.retryCount + 1 >= MAX_RETRY

                    if (isPermanentClientError || exhausted) {
                        outboxDao.markFailed(
                            event.eventId,
                            FormatUtils.beijingNowIsoString(),
                            buildString {
                                if (code != null) append("[$code] ")
                                append(e.message ?: "同步失败")
                                if (exhausted && !isPermanentClientError) append("（已重试 $MAX_RETRY 次）")
                            }
                        )
                        Log.e(TAG, "Event ${event.eventId} marked FAILED, user action required")
                        // 不中断后续事件
                    } else {
                        outboxDao.incrementRetry(event.eventId)
                        anyFailed = true
                        // MOB-P1-52：不再直接 return，继续处理后面的事件
                    }
                }
            }

            // 本轮跑完后如果发件箱还有**新写入**的事件，继续下一轮排空
            if (round >= MAX_DRAIN_ROUNDS) {
                Log.w(TAG, "Drain rounds limit reached, scheduling continuation for remaining events")
                if (shouldScheduleContinuation(
                        anyFailed,
                        hasUnattemptedPending(outboxDao, attemptedEventIds)
                    )
                ) {
                    scheduleContinuation()
                }
                break
            }
            }

            // MOB-P1-03: 同步排空独立账本数据库 (looseleaf_ledger.db) 发件箱
            val ledgerOk = try {
                com.looseleaf.feature.ledger.LedgerModule.syncTransactions(onlyIfPending = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (!ledgerOk) {
                anyFailed = true
            }

            if (!anyFailed && ledgerOk) {
                val nextDelayMs = try {
                    com.looseleaf.feature.ledger.LedgerModule.nextPendingDelayMs(applicationContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (nextDelayMs != null) {
                    syncManager.scheduleGraceSync(nextDelayMs)
                }
            }

            // 只要还有**可重试**的失败事件就整体退避重试（WorkManager 会按指数退避再跑一轮）。
            // 下一轮里已成功的事件已从发件箱删除，只会重试剩下失败的那些；
            // 永久失败（4xx / 重试耗尽）的事件已进入 FAILED 态，不会再拖住队列。
            if (anyFailed) {
                Result.retry()
            } else {
                Result.success()
            }
        }
    }
}
