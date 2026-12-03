package com.looseleaf.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.looseleaf.app.data.local.AppDatabase
import com.looseleaf.app.data.local.CachedEntryEntity
import com.looseleaf.app.data.local.OutboxEventEntity
import com.looseleaf.app.data.sync.OfflineMediaEntryPayload
import com.looseleaf.app.data.sync.OfflineMediaFileItem
import com.looseleaf.app.data.sync.OutboxSyncWorker
import com.looseleaf.app.data.sync.SyncManager
import com.looseleaf.app.data.sync.SyncMerger
import com.looseleaf.app.model.CreateEntryRequest
import com.looseleaf.app.model.LifeEntry
import com.looseleaf.app.utils.FormatUtils
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 同步一致性复核的回归测试：
 * - CREATE 返回 410 时，本地临时行与 CREATE 事件必须一起丢弃；
 * - 发件箱达到单次运行上限后，只有「还有未尝试事件且无重试失败」才续排；
 * - 分页恰好用满上限、最后一页是短页时不能被误判为超限。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncConsistencyRegressionTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun event(
        eventId: String,
        entityType: String = "entry",
        action: String = "CREATE",
        localTargetId: Long = -1L,
        createdAt: String = FormatUtils.beijingNowIsoString()
    ) = OutboxEventEntity(
        eventId = eventId,
        entityType = entityType,
        action = action,
        payload = "{}",
        localTargetId = localTargetId,
        createdAt = createdAt
    )

    @Test
    fun `410 清理会同时删除本地临时散页与 CREATE 事件`() = runBlocking {
        val tempId = -401L
        db.entryDao().insert(
            CachedEntryEntity(
                localId = tempId,
                title = "待丢弃散页",
                content = "服务端已 purge",
                syncStatus = "PENDING_CREATE"
            )
        )
        val create = event(eventId = "ev-entry-410", localTargetId = tempId)
        db.outboxDao().insert(create)

        SyncManager.discardGoneCreate(db, create) {
            db.entryDao().deleteByLocalId(tempId)
        }

        assertNull("本地临时散页必须删除", db.entryDao().getEntryByLocalId(tempId))
        assertNull("CREATE 事件必须消费掉，避免死信反复重试", db.outboxDao().findEventById(create.eventId))
    }

    @Test
    fun `发件箱续排只统计未尝试且不在宽限期的待发事件`() = runBlocking {
        val old = FormatUtils.toBeijingIsoString(
            Instant.now().minus(1, ChronoUnit.HOURS)
        )
        val attempted = event(
            eventId = "ev-attempted",
            action = "UPDATE",
            localTargetId = 1L,
            createdAt = old
        )
        val unattempted = event(
            eventId = "ev-unattempted",
            action = "UPDATE",
            localTargetId = 2L,
            createdAt = old
        )
        db.outboxDao().insert(attempted)
        db.outboxDao().insert(unattempted)

        assertTrue(
            "排除本轮已尝试事件后仍有待发事件，应续排",
            OutboxSyncWorker.hasUnattemptedPending(db.outboxDao(), setOf(attempted.eventId))
        )
        assertFalse(
            "全部事件都已尝试过，不应再续排",
            OutboxSyncWorker.hasUnattemptedPending(
                db.outboxDao(),
                setOf(attempted.eventId, unattempted.eventId)
            )
        )

        // 只剩宽限期内的 DELETE：必须先等撤销窗口，不能立即续排。
        db.outboxDao().delete(attempted)
        db.outboxDao().delete(unattempted)
        db.outboxDao().insert(
            event(
                eventId = "ev-grace-delete",
                action = "DELETE",
                localTargetId = 3L
            )
        )
        assertFalse(
            "宽限期内的删除事件不算可续排的待发事件",
            OutboxSyncWorker.hasUnattemptedPending(db.outboxDao(), emptySet())
        )
    }

    @Test
    fun `发件箱续排决策：有可重试失败时交给退避重试`() {
        assertTrue(OutboxSyncWorker.shouldScheduleContinuation(anyFailed = false, hasUnattempted = true))
        assertFalse(
            "有失败事件时整体退避重试，避免续排把重试次数烧光",
            OutboxSyncWorker.shouldScheduleContinuation(anyFailed = true, hasUnattempted = true)
        )
        assertFalse(OutboxSyncWorker.shouldScheduleContinuation(anyFailed = false, hasUnattempted = false))
    }

    @Test
    fun `分页恰好用满上限且最后一页是短页时不算超限`() {
        assertFalse(
            "第 MAX_PAGES 页是短页说明已到末页，不能误报超限",
            SyncManager.paginationExceeded(reachedEnd = true, pages = 200, maxPages = 200)
        )
        assertFalse(
            "还没用满页数且已到末页，更不算超限",
            SyncManager.paginationExceeded(reachedEnd = true, pages = 1, maxPages = 200)
        )
    }

    @Test
    fun `分页用满上限且没有短页时判定超限`() {
        assertTrue(
            "每页都是满页且用满 200 页，说明数据没拉完",
            SyncManager.paginationExceeded(reachedEnd = false, pages = 200, maxPages = 200)
        )
        assertFalse(
            "未用满页数时仍可继续翻页",
            SyncManager.paginationExceeded(reachedEnd = false, pages = 199, maxPages = 200)
        )
    }

    @Test
    fun `增量与全量合并不得覆盖本地 PENDING_UPDATE 与 PENDING_CREATE 行`() = runBlocking {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        val pendingCreateId = db.entryDao().insert(
            CachedEntryEntity(
                localId = 0L,
                serverId = null,
                title = "离线新建草稿",
                content = "尚未上传的正文",
                occurredAt = "2026-12-01T10:00:00+08:00",
                syncStatus = SyncManager.STATUS_PENDING_CREATE
            )
        )
        val pendingUpdateId = db.entryDao().insert(
            CachedEntryEntity(
                localId = 0L,
                serverId = 77L,
                title = "本地修改标题",
                content = "本地修改正文",
                occurredAt = "2026-12-01T11:00:00+08:00",
                syncStatus = SyncManager.STATUS_PENDING_UPDATE
            )
        )

        val remote = listOf(
            LifeEntry(
                id = 77L,
                type = "life",
                title = "服务端旧标题",
                content = "服务端旧正文",
                occurredAt = "2026-12-01T11:00:00+08:00",
                updatedAt = "2026-12-01T11:00:00+08:00",
                attachments = emptyList()
            ),
            LifeEntry(
                id = 88L,
                type = "life",
                title = "远端新散页",
                content = "正常落库",
                occurredAt = "2026-12-01T12:00:00+08:00",
                updatedAt = "2026-12-01T12:00:00+08:00",
                attachments = emptyList()
            )
        )

        SyncMerger.upsertEntriesWithFreshIndex(db, remote, json)
        val indexMap = db.entryDao().getEntrySyncIndex().mapNotNull { i -> i.serverId?.let { it to i } }.toMap()
        SyncMerger.finalizeFullEntries(db, setOf(88L), indexMap)

        val afterCreate = db.entryDao().getEntryByLocalId(pendingCreateId)!!
        val afterUpdate = db.entryDao().getEntryByLocalId(pendingUpdateId)!!
        assertEquals("离线新建草稿", afterCreate.title)
        assertEquals("本地修改标题", afterUpdate.title)
        assertEquals("本地修改正文", afterUpdate.content)
        assertEquals(SyncManager.STATUS_PENDING_UPDATE, afterUpdate.syncStatus)
        assertEquals("远端新散页", db.entryDao().getEntryByServerId(88L)?.title)
    }

    @Test
    fun `放弃失败的 media_entry 发件箱事件会同步删除本地暂存图片文件`() = runBlocking {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val stagedDir = File(context.filesDir, "outbox_media").apply { mkdirs() }
        val stagedFile = File(stagedDir, "failed_orphan_test.jpg").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        assertTrue(stagedFile.exists())

        val entryLocalId = db.entryDao().insert(
            CachedEntryEntity(
                localId = 0L,
                serverId = null,
                title = "失败图文",
                content = "待清理",
                occurredAt = "2026-12-01T10:00:00+08:00",
                syncStatus = SyncManager.STATUS_PENDING_CREATE
            )
        )
        val mediaPayload = OfflineMediaEntryPayload(
            localImageFilePath = stagedFile.absolutePath,
            files = listOf(OfflineMediaFileItem(filePath = stagedFile.absolutePath)),
            req = CreateEntryRequest(
                type = "life",
                title = "失败图文",
                content = "待清理",
                occurredAt = "2026-12-01T10:00:00+08:00"
            )
        )
        db.outboxDao().insert(
            OutboxEventEntity(
                eventId = "ev-failed-media-1",
                entityType = "media_entry",
                action = "CREATE",
                payload = json.encodeToString(mediaPayload),
                localTargetId = entryLocalId,
                failedAt = FormatUtils.beijingNowIsoString(),
                lastError = "模拟永久失败"
            )
        )

        val discarded = SyncManager.discardFailedEventsInDb(db, json)
        assertTrue(discarded)
        assertFalse("本地暂存相纸文件必须随失败事件一起删除", stagedFile.exists())
        assertNull(db.entryDao().getEntryByLocalId(entryLocalId))
        assertNull(db.outboxDao().findEventById("ev-failed-media-1"))
    }

    @Test
    fun `EntryDao isFailed 筛选仅匹配 entry 与 media_entry，不与同 localTargetId 的 wish 失败事件串线`() = runBlocking {
        val sharedId = 55L
        val healthyEntryId = db.entryDao().insert(
            CachedEntryEntity(
                localId = sharedId,
                serverId = 55L,
                title = "正常散页",
                content = "不应该被心愿失败误标红",
                occurredAt = "2026-12-01T10:00:00+08:00",
                syncStatus = SyncManager.STATUS_SYNCED
            )
        )
        val failedEntryId = db.entryDao().insert(
            CachedEntryEntity(
                localId = 56L,
                serverId = 56L,
                title = "同步失败散页",
                content = "应该命中 isFailed",
                occurredAt = "2026-12-01T11:00:00+08:00",
                syncStatus = SyncManager.STATUS_PENDING_UPDATE
            )
        )

        // 插入一个 local_target_id 与 healthyEntryId 相同的失败 wish 事件，以及一个真正的 failed entry 事件
        db.outboxDao().insert(
            OutboxEventEntity(
                eventId = "ev-failed-wish-55",
                entityType = "wish",
                action = "UPDATE",
                payload = "{}",
                localTargetId = healthyEntryId,
                failedAt = FormatUtils.beijingNowIsoString(),
                lastError = "wish failed"
            )
        )
        db.outboxDao().insert(
            OutboxEventEntity(
                eventId = "ev-failed-entry-56",
                entityType = "entry",
                action = "UPDATE",
                payload = "{}",
                localTargetId = failedEntryId,
                failedAt = FormatUtils.beijingNowIsoString(),
                lastError = "entry failed"
            )
        )

        val failedEntries = db.entryDao().getEntriesPageFiltered(
            startIso = null,
            endIso = null,
            monthOnly = null,
            hasCategories = false,
            includeDaily = false,
            includeWish = false,
            includeGallery = false,
            galleryCategories = listOf("\u0000"),
            hasImage = false,
            isPending = false,
            isFailed = true,
            limit = 50,
            offset = 0
        )
        assertEquals(listOf(failedEntryId), failedEntries.map { it.localId })
    }
}
