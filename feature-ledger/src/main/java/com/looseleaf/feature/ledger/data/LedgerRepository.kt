package com.looseleaf.feature.ledger.data

import android.content.Context
import androidx.room.withTransaction
import com.looseleaf.app.data.api.APIClient
import com.looseleaf.app.data.api.APIException
import com.looseleaf.app.data.api.ResponseMeta
import com.looseleaf.app.data.security.CredentialStore
import com.looseleaf.app.model.*
import com.looseleaf.app.utils.CurrencyCatalog
import com.looseleaf.app.utils.FormatUtils
import com.looseleaf.app.utils.TransactionCategorizer
import kotlin.math.abs
import com.looseleaf.feature.ledger.service.AutoLedgerCategoryMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

// 与后端 backend/internal/db/db.go DefaultCategorySeeds 严格对齐（全 2 字扁平大类，隐藏好物购置/利息手续费）
internal val HiddenSystemExpenseCategories = setOf("好物购置", "利息手续费")

internal val DefaultExpenseCategoryOptions = listOf(
    CategoryOption(scope = "expense", name = "餐饮", sortOrder = 10, isBuiltin = true),
    CategoryOption(scope = "expense", name = "交通", sortOrder = 20, isBuiltin = true),
    CategoryOption(scope = "expense", name = "购物", sortOrder = 30, isBuiltin = true),
    CategoryOption(scope = "expense", name = "居家", sortOrder = 40, isBuiltin = true),
    CategoryOption(scope = "expense", name = "订阅", sortOrder = 50, isBuiltin = true),
    CategoryOption(scope = "expense", name = "娱乐", sortOrder = 60, isBuiltin = true),
    CategoryOption(scope = "expense", name = "医疗", sortOrder = 70, isBuiltin = true),
    CategoryOption(scope = "expense", name = "学习", sortOrder = 80, isBuiltin = true),
    CategoryOption(scope = "expense", name = "其他", sortOrder = 90, isBuiltin = true)
)
internal val DefaultIncomeCategoryOptions = listOf(
    CategoryOption(scope = "income", name = "工资", sortOrder = 10, isBuiltin = true),
    CategoryOption(scope = "income", name = "副业", sortOrder = 20, isBuiltin = true),
    CategoryOption(scope = "income", name = "理财", sortOrder = 30, isBuiltin = true),
    CategoryOption(scope = "income", name = "退款", sortOrder = 40, isBuiltin = true),
    CategoryOption(scope = "income", name = "其他", sortOrder = 50, isBuiltin = true)
)
internal val DefaultExpenseCategories = DefaultExpenseCategoryOptions.map { it.name }
internal val DefaultIncomeCategories = DefaultIncomeCategoryOptions.map { it.name }
internal val DefaultPaymentMethods = listOf("微信支付", "支付宝", "银行卡", "信用卡", "现金", "其他")

internal data class LedgerSnapshot(
    val expenseCategories: List<String> = DefaultExpenseCategories,
    val incomeCategories: List<String> = DefaultIncomeCategories,
    val paymentMethods: List<String> = DefaultPaymentMethods,
    val expenseCategoryOptions: List<CategoryOption> = DefaultExpenseCategoryOptions,
    val incomeCategoryOptions: List<CategoryOption> = DefaultIncomeCategoryOptions,
    val paymentCategoryOptions: List<CategoryOption> = emptyList(),
    val creditChannels: List<CreditChannel> = emptyList(),
    val installmentPlans: List<InstallmentPlanItemSummary> = emptyList(),
    val installmentSummary: InstallmentSummary? = null,
    val upcomingInstallmentItems: List<UpcomingInstallmentItem> = emptyList(),
    val exchangeRates: Map<String, Double> = CurrencyCatalog.DEFAULT_RATES_TO_CNY,
    val exchangeRatesUpdatedAt: String? = null
) {
    fun categoryKeywordsForType(type: String): Map<String, List<String>> {
        val opts = if (type == "income") incomeCategoryOptions else expenseCategoryOptions
        return opts.mapNotNull { opt ->
            val kws = TransactionCategorizer.parseKeywords(opt.keywords)
            if (kws.isEmpty()) null else opt.name to kws
        }.toMap()
    }

    fun categoryGroupMap(type: String): Map<String, String> {
        val opts = if (type == "income") incomeCategoryOptions else expenseCategoryOptions
        return opts.associate { it.name to it.groupName }
    }
}

internal data class LedgerDeleteUndoTicket(
    val entity: CachedTransactionEntity,
    val pendingUpdatePayload: String? = null
)

internal data class FlushOutcome(
    val hasPushed: Boolean,
    val hasTransientFailure: Boolean,
    val isUnauthorized: Boolean = false,
    val hasPushedInstallment: Boolean = false
)

/**
 * 账本核心仓储与数据管理中心 (LedgerRepository)
 * 独立管理 looseleaf_ledger.db、分类字典缓存、分期渠道、资产大盘与同步链路。
 */
internal object LedgerRepository {

    internal const val MAX_RETRY = 10

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = false
    }
    private val syncMutex = Mutex()
    private val flushMutex = Mutex()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var customApiClient: APIClient? = null

    @Volatile
    private var customCredentialStore: CredentialStore? = null

    private const val METADATA_TTL_MS = 30_000L
    internal const val DELETE_GRACE_PERIOD_MS = 8_000L

    @Volatile
    private var lastMetadataRefreshTime: Long = 0L

    private val flushScheduleLock = Any()

    @Volatile
    private var immediateFlushJob: Job? = null

    @Volatile
    private var delayedFlushJob: Job? = null

    private val _snapshot = MutableStateFlow(LedgerSnapshot())
    val snapshot: StateFlow<LedgerSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var initialized = false

    fun init(
        context: Context,
        credentialStore: CredentialStore? = null,
        apiClient: APIClient? = null
    ) {
        synchronized(this) {
            appContext = context.applicationContext
            customCredentialStore = credentialStore
            customApiClient = apiClient
            restoreCachedCategoriesFromPrefs()
            restoreCachedExchangeRatesFromPrefs()
        }
        repoScope.launch {
            runCatching {
                val db = LedgerDatabase.getInstance(context.applicationContext)
                db.transactionDao().deleteSyncedShadowsOfPending()
                db.transactionDao().deleteDuplicateServerIds()
            }
        }
    }

    /**
     * 供 Application.onCreate 同步挂接 applicationContext（零磁盘 IO），
     * 防止首帧渲染时 transactionsForMonth 误返回永久空 Flow。
     */
    fun attachContextOnly(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    /**
     * 供后台服务（如 NotificationListenerService 冷启动唤醒）调用：
     * 避免 Application.onCreate 异步 init 尚未完成时访问数据库或分类字典抛异常。
     */
    fun ensureInitialized(context: Context) {
        if (appContext != null) return
        synchronized(this) {
            if (appContext == null) {
                appContext = context.applicationContext
                restoreCachedCategoriesFromPrefs()
                restoreCachedExchangeRatesFromPrefs()
            }
        }
    }

    private fun getBaseUrlHash(): Int {
        val baseUrl = customApiClient?.baseUrl
            ?: appContext?.let { APIClient.getInstance(it).baseUrl }
            ?: "default"
        return baseUrl.hashCode()
    }

    private fun restoreCachedCategoriesFromPrefs() {
        val prefs = getSyncPrefs() ?: return
        val hash = getBaseUrlHash()
        val rawOptions = prefs.getString("cached_cat_options_v3_$hash", null)
        if (!rawOptions.isNullOrBlank()) {
            val restored = runCatching { json.decodeFromString<List<CategoryOption>>(rawOptions) }.getOrNull()
            if (!restored.isNullOrEmpty()) {
                applyFetchedCategories(restored, persist = false)
                return
            }
        }
        val expense = decodeStringList(prefs.getString("cached_cat_expense_$hash", null))
            .filterNot { it in HiddenSystemExpenseCategories }
        val income = decodeStringList(prefs.getString("cached_cat_income_$hash", null))
        val payments = decodeStringList(prefs.getString("cached_cat_payment_$hash", null))
        if (expense.isNotEmpty() || income.isNotEmpty() || payments.isNotEmpty()) {
            val defaultExpByName = DefaultExpenseCategoryOptions.associateBy { it.name }
            val defaultIncByName = DefaultIncomeCategoryOptions.associateBy { it.name }
            _snapshot.update {
                it.copy(
                    expenseCategories = expense.ifEmpty { it.expenseCategories },
                    incomeCategories = income.ifEmpty { it.incomeCategories },
                    paymentMethods = payments.ifEmpty { it.paymentMethods },
                    expenseCategoryOptions = if (expense.isNotEmpty()) {
                        expense.map { name -> defaultExpByName[name] ?: CategoryOption(scope = "expense", name = name) }
                    } else it.expenseCategoryOptions,
                    incomeCategoryOptions = if (income.isNotEmpty()) {
                        income.map { name -> defaultIncByName[name] ?: CategoryOption(scope = "income", name = name) }
                    } else it.incomeCategoryOptions
                )
            }
        }
    }

    private fun saveCachedCategoriesToPrefs(
        allCats: List<CategoryOption>,
        expense: List<String>,
        income: List<String>,
        payments: List<String>
    ) {
        val prefs = getSyncPrefs() ?: return
        val hash = getBaseUrlHash()
        prefs.edit().apply {
            if (allCats.isNotEmpty()) putString("cached_cat_options_v3_$hash", json.encodeToString(allCats))
            if (expense.isNotEmpty()) putString("cached_cat_expense_$hash", json.encodeToString(expense))
            if (income.isNotEmpty()) putString("cached_cat_income_$hash", json.encodeToString(income))
            if (payments.isNotEmpty()) putString("cached_cat_payment_$hash", json.encodeToString(payments))
        }.apply()
    }

    private fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }
            .getOrDefault(emptyList())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun applyFetchedCategories(allCats: List<CategoryOption>, persist: Boolean = true) {
        val expenseOpts = allCats
            .filter { it.scope == "expense" && it.name.isNotBlank() && it.name.trim() !in HiddenSystemExpenseCategories }
            .distinctBy { it.name.trim() }
            .map { opt -> opt.copy(name = opt.name.trim(), groupName = "") }
        val incomeOpts = allCats
            .filter { it.scope == "income" && it.name.isNotBlank() }
            .distinctBy { it.name.trim() }
            .map { opt -> opt.copy(name = opt.name.trim(), groupName = "") }
        val expense = expenseOpts.map { it.name }
        val income = incomeOpts.map { it.name }
        val paymentOpts = allCats
            .filter { it.scope == "payment" && it.name.isNotBlank() }
            .distinctBy { it.name.trim() }
            .map { opt -> opt.copy(name = opt.name.trim(), groupName = "") }
        val payments = paymentOpts.map { it.name }
        _snapshot.update {
            it.copy(
                expenseCategories = expense.ifEmpty { DefaultExpenseCategories },
                incomeCategories = income.ifEmpty { DefaultIncomeCategories },
                paymentMethods = payments.ifEmpty { DefaultPaymentMethods },
                expenseCategoryOptions = expenseOpts.ifEmpty { DefaultExpenseCategoryOptions },
                incomeCategoryOptions = incomeOpts.ifEmpty { DefaultIncomeCategoryOptions },
                paymentCategoryOptions = paymentOpts
            )
        }
        if (persist) {
            saveCachedCategoriesToPrefs(expenseOpts + incomeOpts + paymentOpts, expense, income, payments)
        }
    }

    private fun restoreCachedExchangeRatesFromPrefs() {
        val prefs = getSyncPrefs() ?: return
        val hash = getBaseUrlHash()
        val rawRates = prefs.getString("cached_exchange_rates_v1_$hash", null) ?: return
        val parsed = runCatching { json.decodeFromString<Map<String, Double>>(rawRates) }.getOrNull() ?: return
        if (parsed.isEmpty()) return
        val merged = CurrencyCatalog.DEFAULT_RATES_TO_CNY.toMutableMap()
        parsed.forEach { (k, v) ->
            val code = CurrencyCatalog.normalizeCode(k)
            if (v.isFinite() && v > 0.0) {
                merged[code] = v
            }
        }
        merged["CNY"] = 1.0
        val updatedAt = prefs.getString("cached_exchange_rates_updated_v1_$hash", null)
        _snapshot.update { it.copy(exchangeRates = merged, exchangeRatesUpdatedAt = updatedAt) }
    }

    private fun saveCachedExchangeRatesToPrefs(rates: Map<String, Double>, updatedAt: String?) {
        val prefs = getSyncPrefs() ?: return
        val hash = getBaseUrlHash()
        prefs.edit().apply {
            putString("cached_exchange_rates_v1_$hash", json.encodeToString(rates))
            if (!updatedAt.isNullOrBlank()) {
                putString("cached_exchange_rates_updated_v1_$hash", updatedAt)
            }
        }.apply()
    }

    internal fun rateToCny(currencyCode: String): Double {
        val norm = CurrencyCatalog.normalizeCode(currencyCode)
        return _snapshot.value.exchangeRates[norm] ?: CurrencyCatalog.defaultRateToCny(norm)
    }

    internal fun currentCategoriesForType(type: String): List<String> {
        val snap = _snapshot.value
        return if (type == "income") snap.incomeCategories else snap.expenseCategories
    }

    internal fun resolveCategoryForScope(
        type: String,
        text: String,
        preferredCategory: String? = null,
        validCategories: List<String>? = null
    ): String {
        val normalizedType = if (type == "income") "income" else "expense"
        val snap = _snapshot.value
        val dictionary = (validCategories ?: currentCategoriesForType(normalizedType))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val preferred = preferredCategory?.trim().orEmpty()
        if (preferred.isNotEmpty() && (dictionary.isEmpty() || preferred in dictionary)) {
            return preferred
        }
        return FormatUtils.inferCategoryFromText(
            text = text,
            knownCategories = dictionary,
            type = normalizedType,
            categoryKeywords = snap.categoryKeywordsForType(normalizedType),
            learnedMerchantRules = AutoLedgerCategoryMemory.lookupMap(appContext, normalizedType)
        )
    }

    internal fun isCategoryNotInDictionaryError(e: Throwable): Boolean {
        val apiErr = e as? APIException ?: return false
        return apiErr.code == 400 && apiErr.message.contains("分类不存在于分类字典")
    }

    private fun requireDatabase(): LedgerDatabase {
        val ctx = appContext ?: throw IllegalStateException("LedgerRepository.init(context) must be called first")
        return LedgerDatabase.getInstance(ctx)
    }

    private fun getApiClient(): APIClient {
        customApiClient?.let { return it }
        val ctx = appContext ?: throw IllegalStateException("LedgerRepository.init(context) must be called first")
        return APIClient.getInstance(ctx)
    }

    private fun getSyncPrefs(): android.content.SharedPreferences? {
        return appContext?.getSharedPreferences("looseleaf_ledger_sync_prefs", Context.MODE_PRIVATE)
    }

    private fun getCursorKey(): String {
        val baseUrl = customApiClient?.baseUrl ?: appContext?.let { APIClient.getInstance(it).baseUrl } ?: "default"
        return "cursor_" + baseUrl.hashCode()
    }

    /**
     * P1-1：供冷启动调度判断是否存在账本积压事件。
     * 账本库独立于主库，主库计数为 0 时也必须能唤醒 OutboxSyncWorker。
     */
    suspend fun pendingOutboxCount(): Int = withContext(Dispatchers.IO) {
        runCatching { requireDatabase().outboxDao().countPendingEvents() }.getOrDefault(0)
    }

    fun getStoredCursor(): String? = getSyncPrefs()?.getString(getCursorKey(), null)

    fun saveCursor(cursor: String) {
        getSyncPrefs()?.edit()?.putString(getCursorKey(), cursor)?.apply()
    }

    fun clearCursor() {
        getSyncPrefs()?.edit()?.remove(getCursorKey())?.apply()
    }

    /**
     * P1 分页修复配套：一次性清空账目游标。
     *
     * 旧版增量分页把真实软删行误判为末页，提前停止后仍推进游标；
     * 已漏拉的记录不会因为客户端升级而自动回来。这里在每个中枢首次同步前
     * 清空一次游标，强制走全量补拉，用独立标记保证只执行一次。
     */
    internal fun resetCursorForPaginationFixIfNeeded() {
        val prefs = getSyncPrefs() ?: return
        val resetKey = getCursorResetKey()
        if (prefs.getBoolean(resetKey, false)) return
        prefs.edit()
            .remove(getCursorKey())
            .putBoolean(resetKey, true)
            .apply()
    }

    private fun getCursorResetKey(): String {
        val baseUrl = customApiClient?.baseUrl
            ?: appContext?.let { APIClient.getInstance(it).baseUrl }
            ?: "default"
        return "cursor_reset_pagination_fix_v1_" + baseUrl.hashCode()
    }

    suspend fun <T> withSyncLock(block: suspend () -> T): T {
        return syncMutex.withLock { block() }
    }

    var onScheduleSyncListener: (() -> Unit)? = null
    var onScheduleDelayedSyncListener: ((Long) -> Unit)? = null

    fun scheduleOutboxFlush(delayMs: Long = 0L) {
        appContext ?: return
        synchronized(flushScheduleLock) {
            if (delayMs > 0L) {
                delayedFlushJob?.cancel()
                delayedFlushJob = repoScope.launch {
                    delay(delayMs + 150L)
                    runCatching { pullLedgerData() }
                    runCatching { onScheduleSyncListener?.invoke() }
                }
                // 同时写入 WorkManager 延迟任务，防止 8s 宽限或退避期间进程被杀导致任务丢失
                runCatching { onScheduleDelayedSyncListener?.invoke(delayMs + 250L) }
            } else {
                if (immediateFlushJob?.isActive == true) {
                    return
                }
                immediateFlushJob = repoScope.launch {
                    runCatching { pullLedgerData() }
                }
                runCatching {
                    onScheduleSyncListener?.invoke()
                }
            }
        }
    }

    suspend fun nextPendingDelayMs(context: Context): Long? = withContext(Dispatchers.IO) {
        val nowIso = Instant.now().toString()
        val earliest = LedgerDatabase.getInstance(context).outboxDao().getEarliestFuturePendingRetryAt(nowIso)
            ?: return@withContext null
        val target = runCatching { Instant.parse(earliest) }.getOrNull() ?: return@withContext 250L
        (target.toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(250L)
    }

    // ──────────────────────────── 流水查询 Flow ────────────────────────────

    fun transactionsForMonth(range: MonthRange): Flow<List<Transaction>> {
        val db = appContext?.let { LedgerDatabase.getInstance(it) } ?: return flowOf(emptyList())
        return db.transactionDao().getTransactionsInRangeFlow(range.startIso, range.endIso)
            .catch { emit(emptyList()) }
            .map { entities -> entities.map { it.toDomainModel() }.distinctBy { it.id } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    // ──────────────────────────── 乐观 CUD 操作（原子事务 + 意图合并 + 幂等） ────────────────────────────

    suspend fun createTransactionOptimistic(req: CreateTransactionRequest): Long = withContext(Dispatchers.IO) {
        val db = requireDatabase()
        val clientRequestId = req.clientRequestId ?: UUID.randomUUID().toString()
        val enqueuedReq = req.copy(
            occurredAt = FormatUtils.normalizeBeijingIsoOrRaw(req.occurredAt),
            clientRequestId = clientRequestId
        )
        val nowIso = Instant.now().toString()

        db.withTransaction {
            val normCurrency = CurrencyCatalog.normalizeCode(enqueuedReq.currency)
            val resolvedOriginal = (enqueuedReq.originalAmount ?: 0L).let {
                if (it > 0L) it else enqueuedReq.amount
            }
            val reqRate = enqueuedReq.exchangeRate
            val resolvedRate = when {
                normCurrency == "CNY" -> 1.0
                reqRate != null && reqRate > 0.0 -> reqRate
                resolvedOriginal > 0L && enqueuedReq.amount > 0L -> CurrencyCatalog.computeRate(enqueuedReq.amount, resolvedOriginal)
                else -> rateToCny(normCurrency)
            }
            val txEntity = CachedTransactionEntity(
                amount = enqueuedReq.amount,
                currency = normCurrency,
                originalAmount = resolvedOriginal,
                exchangeRate = resolvedRate,
                type = enqueuedReq.type,
                category = enqueuedReq.category,
                title = enqueuedReq.title,
                note = enqueuedReq.note,
                paymentMethod = enqueuedReq.paymentMethod,
                occurredAt = enqueuedReq.occurredAt,
                wishId = enqueuedReq.wishId,
                isInstallment = enqueuedReq.isInstallment ?: false,
                installmentChannelCode = enqueuedReq.installmentChannelCode,
                installmentTotalAmount = enqueuedReq.installmentTotalAmount,
                installmentMonths = enqueuedReq.installmentMonths,
                installmentMonthlyPay = enqueuedReq.installmentMonthlyPay,
                installmentRemainMonths = enqueuedReq.installmentRemainMonths,
                repaymentDay = enqueuedReq.repaymentDay,
                syncStatus = "PENDING_CREATE",
                createdAt = enqueuedReq.occurredAt
            )

            val localId = db.transactionDao().insert(txEntity)
            val sequence = db.outboxDao().getNextSequence()

            db.outboxDao().insert(
                LedgerOutboxEventEntity(
                    eventId = UUID.randomUUID().toString(),
                    action = "CREATE",
                    payload = json.encodeToString(enqueuedReq),
                    localTargetId = localId,
                    serverTargetId = null,
                    clientRequestId = clientRequestId,
                    sequence = sequence,
                    enqueuedAt = nowIso
                )
            )
            localId
        }.also {
            scheduleOutboxFlush()
        }
    }

    suspend fun updateTransactionOptimistic(
        txId: Long,
        req: CreateTransactionRequest
    ): Boolean = withContext(Dispatchers.IO) {
        val db = requireDatabase()
        updateTransactionOptimisticInDb(db, txId, req).also { success ->
            if (success) scheduleOutboxFlush()
        }
    }

    internal suspend fun updateTransactionOptimisticInDb(
        db: LedgerDatabase,
        txId: Long,
        req: CreateTransactionRequest
    ): Boolean {
        val nowIso = Instant.now().toString()

        return db.withTransaction {
            val entity = if (txId < 0) {
                db.transactionDao().getTransactionByLocalId(-txId)
            } else {
                db.transactionDao().getTransactionByServerId(txId)
                    ?: db.transactionDao().getTransactionByLocalId(txId)
            } ?: return@withTransaction false

            // 注意：必须同时查包含死信（failed_at != NULL）的 CREATE 事件；
            // 否则本地自动记账 CREATE 因 400 进死信后，用户手动编辑改分类会命中不了活跃事件，
            // 导致误插入 serverTargetId=null 的孤儿 UPDATE 且旧死信 CREATE 永远无法恢复。
            val existingCreateEvent = db.outboxDao().findEventByTarget(entity.localId, "CREATE")
            val existingActiveEvent = db.outboxDao().findActiveEventByLocalTarget(entity.localId)
            val isLocalPendingCreate = entity.serverId == null ||
                existingActiveEvent?.action == "CREATE" ||
                existingCreateEvent != null

            val normalizedOccurredAt = FormatUtils.normalizeBeijingIsoOrRaw(req.occurredAt)
            val targetCurrency = if (req.currency != null) {
                CurrencyCatalog.normalizeCode(req.currency)
            } else {
                CurrencyCatalog.normalizeCode(entity.currency)
            }
            val reqOrig = req.originalAmount
            val targetOriginal: Long = when {
                targetCurrency == "CNY" -> req.amount
                reqOrig != null && reqOrig > 0L -> reqOrig
                entity.originalAmount > 0L -> entity.originalAmount
                else -> req.amount
            }
            val reqRate = req.exchangeRate
            val targetRate: Double = when {
                targetCurrency == "CNY" -> 1.0
                reqRate != null && reqRate > 0.0 -> reqRate
                targetOriginal > 0L && req.amount > 0L -> CurrencyCatalog.computeRate(req.amount, targetOriginal)
                entity.exchangeRate > 0.0 -> entity.exchangeRate
                else -> rateToCny(targetCurrency)
            }
            val updatedEntity = entity.copy(
                amount = req.amount,
                currency = targetCurrency,
                originalAmount = targetOriginal,
                exchangeRate = targetRate,
                type = req.type,
                category = req.category,
                title = req.title,
                note = req.note,
                paymentMethod = req.paymentMethod,
                occurredAt = normalizedOccurredAt,
                wishId = req.wishId ?: entity.wishId,
                isInstallment = if (req.clearInstallment) {
                    false
                } else {
                    req.isInstallment ?: entity.isInstallment
                },
                installmentChannelCode = if (req.clearInstallment) null else (req.installmentChannelCode ?: entity.installmentChannelCode),
                installmentTotalAmount = if (req.clearInstallment) null else (req.installmentTotalAmount ?: entity.installmentTotalAmount),
                installmentMonths = if (req.clearInstallment) null else (req.installmentMonths ?: entity.installmentMonths),
                installmentMonthlyPay = if (req.clearInstallment) null else (req.installmentMonthlyPay ?: entity.installmentMonthlyPay),
                installmentRemainMonths = if (req.clearInstallment) {
                    null
                } else {
                    val remain = req.installmentRemainMonths ?: entity.installmentRemainMonths
                    val total = req.installmentMonths ?: entity.installmentMonths
                    if (remain != null && total != null && total > 0) remain.coerceAtMost(total) else remain
                },
                repaymentDay = if (req.clearInstallment) null else (req.repaymentDay ?: entity.repaymentDay),
                syncStatus = if (isLocalPendingCreate) "PENDING_CREATE" else "PENDING_UPDATE"
            )

            db.transactionDao().update(updatedEntity)

            if (isLocalPendingCreate) {
                // 清理历史可能残留的孤儿 UPDATE 事件（serverTargetId == null）
                db.outboxDao().findEventByTarget(entity.localId, "UPDATE")?.let { strayUpdate ->
                    if (strayUpdate.serverTargetId == null) {
                        db.outboxDao().deleteByEventId(strayUpdate.eventId)
                    }
                }

                if (existingCreateEvent != null) {
                    // 本地待同步新建条目（含此前失败进死信的 CREATE）：合并最新编辑载荷并重置为待投递
                    val existingReq = runCatching {
                        json.decodeFromString<CreateTransactionRequest>(existingCreateEvent.payload)
                    }.getOrNull()

                    val mergedReq = if (existingReq != null) {
                        existingReq.copy(
                            amount = req.amount,
                            currency = targetCurrency,
                            originalAmount = targetOriginal,
                            exchangeRate = targetRate,
                            type = req.type,
                            category = req.category,
                            title = req.title,
                            note = req.note,
                            paymentMethod = req.paymentMethod,
                            occurredAt = req.occurredAt,
                            wishId = req.wishId ?: existingReq.wishId,
                            isInstallment = if (req.clearInstallment) false else (req.isInstallment ?: existingReq.isInstallment),
                            clearInstallment = req.clearInstallment,
                            installmentChannelCode = if (req.clearInstallment) null else (req.installmentChannelCode ?: existingReq.installmentChannelCode),
                            installmentTotalAmount = if (req.clearInstallment) null else (req.installmentTotalAmount ?: existingReq.installmentTotalAmount),
                            installmentMonths = if (req.clearInstallment) null else (req.installmentMonths ?: existingReq.installmentMonths),
                            installmentMonthlyPay = if (req.clearInstallment) null else (req.installmentMonthlyPay ?: existingReq.installmentMonthlyPay),
                            installmentRemainMonths = if (req.clearInstallment) null else (req.installmentRemainMonths ?: existingReq.installmentRemainMonths),
                            repaymentDay = if (req.clearInstallment) null else (req.repaymentDay ?: existingReq.repaymentDay),
                            clientRequestId = existingCreateEvent.clientRequestId
                        )
                    } else {
                        req.copy(clientRequestId = existingCreateEvent.clientRequestId)
                    }

                    db.outboxDao().updatePayload(existingCreateEvent.eventId, json.encodeToString(mergedReq))
                    if (existingCreateEvent.failedAt != null || existingCreateEvent.nextRetryAt != null) {
                        db.outboxDao().resetEventToPending(existingCreateEvent.eventId)
                    }
                } else {
                    // 防御分支：本地行尚无 serverId，且原 CREATE 事件已被过期清理 —— 补建 CREATE 事件
                    val clientRequestId = UUID.randomUUID().toString()
                    val sequence = db.outboxDao().getNextSequence()
                    val createPayload = req.copy(
                        wishId = updatedEntity.wishId,
                        clientRequestId = clientRequestId
                    )
                    db.outboxDao().insert(
                        LedgerOutboxEventEntity(
                            eventId = UUID.randomUUID().toString(),
                            action = "CREATE",
                            payload = json.encodeToString(createPayload),
                            localTargetId = entity.localId,
                            serverTargetId = null,
                            clientRequestId = clientRequestId,
                            sequence = sequence,
                            enqueuedAt = nowIso
                        )
                    )
                }
            } else {
                // 已同步上云：按目标合并或新建 UPDATE 事件；若旧 UPDATE 曾进死信则同步清除失败标记
                val existingUpdate = db.outboxDao().findEventByTarget(
                    localTargetId = entity.localId,
                    action = "UPDATE"
                )
                val clientRequestId = existingUpdate?.clientRequestId ?: UUID.randomUUID().toString()
                val updatePayload = req.copy(clientRequestId = clientRequestId)

                if (existingUpdate != null) {
                    db.outboxDao().insert(
                        existingUpdate.copy(
                            payload = json.encodeToString(updatePayload),
                            serverTargetId = entity.serverId,
                            retryCount = 0,
                            nextRetryAt = null,
                            failedAt = null,
                            lastError = null,
                            enqueuedAt = nowIso
                        )
                    )
                } else {
                    val sequence = db.outboxDao().getNextSequence()
                    db.outboxDao().insert(
                        LedgerOutboxEventEntity(
                            eventId = UUID.randomUUID().toString(),
                            action = "UPDATE",
                            payload = json.encodeToString(updatePayload),
                            localTargetId = entity.localId,
                            serverTargetId = entity.serverId,
                            clientRequestId = clientRequestId,
                            sequence = sequence,
                            enqueuedAt = nowIso
                        )
                    )
                }
            }
            true
        }
    }

    suspend fun deleteTransaction(
        idOrLocalId: Long,
        db: LedgerDatabase = requireDatabase()
    ): LedgerDeleteUndoTicket? = withContext(Dispatchers.IO) {
        val nowIso = Instant.now().toString()

        var flushDelayMs = 0L
        val ticket = db.withTransaction {
            val entity = if (idOrLocalId < 0) {
                db.transactionDao().getTransactionByLocalId(-idOrLocalId)
            } else {
                db.transactionDao().getTransactionByServerId(idOrLocalId)
                    ?: db.transactionDao().getTransactionByLocalId(idOrLocalId)
            } ?: return@withTransaction null

            val existingActiveEvent = db.outboxDao().findActiveEventByLocalTarget(entity.localId)
            val isLocalOnly = entity.serverId == null || existingActiveEvent?.action == "CREATE"

            val pendingUpdate = db.outboxDao().findEventByTarget(entity.localId, "UPDATE")
            val pendingUpdatePayload = pendingUpdate?.payload

            if (!isLocalOnly && entity.serverId > 0) {
                // 清除同实体的未发 UPDATE，避免乱序更新覆盖删除
                db.outboxDao().deleteByLocalTarget(entity.localId)

                val clientRequestId = UUID.randomUUID().toString()
                val sequence = db.outboxDao().getNextSequence()
                val graceUntil = Instant.now().plusMillis(DELETE_GRACE_PERIOD_MS).toString()
                db.outboxDao().insert(
                    LedgerOutboxEventEntity(
                        eventId = UUID.randomUUID().toString(),
                        action = "DELETE",
                        payload = "{}",
                        localTargetId = entity.localId,
                        serverTargetId = entity.serverId,
                        clientRequestId = clientRequestId,
                        sequence = sequence,
                        enqueuedAt = nowIso,
                        nextRetryAt = graceUntil
                    )
                )
                // 标记待删除，列表不再展示；在宽限期内可直接撤销还原
                db.transactionDao().markPendingDelete(entity.localId)
                flushDelayMs = DELETE_GRACE_PERIOD_MS
            } else {
                db.outboxDao().deleteByLocalTarget(entity.localId)
                db.transactionDao().deleteByLocalId(entity.localId)
            }

            LedgerDeleteUndoTicket(entity = entity, pendingUpdatePayload = pendingUpdatePayload)
        }
        if (ticket != null && flushDelayMs > 0L) {
            scheduleOutboxFlush(delayMs = flushDelayMs)
        }
        ticket
    }

    suspend fun undoDeleteTransaction(
        ticket: LedgerDeleteUndoTicket,
        db: LedgerDatabase = requireDatabase()
    ): Boolean = withContext(Dispatchers.IO) {
        val entity = ticket.entity
        val serverId = entity.serverId
        val nowIso = Instant.now().toString()

        db.withTransaction {
            val pendingDelete = if (serverId != null && serverId > 0) {
                db.outboxDao().findEventByTarget(entity.localId, "DELETE")
            } else null

            if (pendingDelete != null && serverId != null && serverId > 0) {
                // DELETE 事件仍在发件箱中：撤销事件
                db.outboxDao().deleteByEventId(pendingDelete.eventId)
                if (ticket.pendingUpdatePayload != null) {
                    // P1-1: 撤销删除时保留未同步编辑，恢复为 PENDING_UPDATE 并重新入队 UPDATE 事件
                    db.transactionDao().update(entity.copy(syncStatus = "PENDING_UPDATE"))
                    val clientRequestId = UUID.randomUUID().toString()
                    val sequence = db.outboxDao().getNextSequence()
                    db.outboxDao().insert(
                        LedgerOutboxEventEntity(
                            eventId = UUID.randomUUID().toString(),
                            action = "UPDATE",
                            payload = ticket.pendingUpdatePayload,
                            localTargetId = entity.localId,
                            serverTargetId = serverId,
                            clientRequestId = clientRequestId,
                            sequence = sequence,
                            enqueuedAt = nowIso
                        )
                    )
                } else {
                    db.transactionDao().update(entity.copy(syncStatus = "SYNCED"))
                }
            } else {
                // 本地新增条目撤销删除，或远端已物理删除需重新建账：重新插回本地并入队 CREATE
                val newLocalId = db.transactionDao().insert(
                    entity.copy(localId = 0, serverId = null, syncStatus = "PENDING_CREATE")
                )
                val clientRequestId = UUID.randomUUID().toString()
                val sequence = db.outboxDao().getNextSequence()
                val parsedUpdateReq = ticket.pendingUpdatePayload?.let {
                    runCatching { json.decodeFromString<CreateTransactionRequest>(it) }.getOrNull()
                }
                val createReq = parsedUpdateReq?.copy(clientRequestId = clientRequestId) ?: CreateTransactionRequest(
                    amount = entity.amount,
                    currency = entity.currency,
                    originalAmount = entity.originalAmount,
                    exchangeRate = entity.exchangeRate,
                    type = entity.type,
                    category = entity.category,
                    title = entity.title,
                    note = entity.note,
                    paymentMethod = entity.paymentMethod,
                    occurredAt = entity.occurredAt,
                    wishId = entity.wishId,
                    isInstallment = entity.isInstallment.takeIf { it },
                    installmentChannelCode = entity.installmentChannelCode,
                    installmentTotalAmount = entity.installmentTotalAmount,
                    installmentMonths = entity.installmentMonths,
                    installmentMonthlyPay = entity.installmentMonthlyPay,
                    repaymentDay = entity.repaymentDay,
                    clientRequestId = clientRequestId
                )
                db.outboxDao().insert(
                    LedgerOutboxEventEntity(
                        eventId = UUID.randomUUID().toString(),
                        action = "CREATE",
                        payload = json.encodeToString(createReq),
                        localTargetId = newLocalId,
                        serverTargetId = null,
                        clientRequestId = clientRequestId,
                        sequence = sequence,
                        enqueuedAt = nowIso
                    )
                )
            }

            true
        }.also { success ->
            if (success) scheduleOutboxFlush()
        }
    }

    // ──────────────────────────── 接口并行拉取、增量游标与数据同步 ────────────────────────────

    /**
     * 后台同步入口：返回 true 表示账本同步完成且不存在待重试的临时推送失败；
     * 返回 false 表示仍有临时网络 / 服务端故障，调用方（如 OutboxSyncWorker）应返回 Result.retry()。
     */
    suspend fun syncTransactions(force: Boolean = false, onlyIfPending: Boolean = false): Boolean {
        if (onlyIfPending && pendingOutboxCount() == 0) return true
        return pullLedgerData(force = force).fold(
            onSuccess = { noTransientFailure -> noTransientFailure },
            onFailure = { err ->
                if (err is CancellationException) throw err
                (err as? APIException)?.code == 401
            }
        )
    }

    suspend fun pullLedgerData(force: Boolean = false): Result<Boolean> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            runCatching {
                val api = getApiClient()
                // P1：旧版分页可能已漏拉账目；每个中枢首次同步前强制全量补拉一次。
                resetCursorForPaginationFixIfNeeded()
                // 1. 仅在尚未初始化分类字典时先拉全量元数据，以便修复历史分类死信；否则延后到推送后合并为一次拉取
                val now = System.currentTimeMillis()
                var refreshedMetadata = false
                if (!initialized) {
                    refreshAll(api, force = true)
                    lastMetadataRefreshTime = now
                    refreshedMetadata = true
                }

                val db = appContext?.let { LedgerDatabase.getInstance(it) } ?: return@runCatching true

                // 1.5 若服务端权威分类字典已拉取成功，自动修复此前因「分类不存在于分类字典」卡死的历史死信
                if (initialized) {
                    repairCategoryFailedEvents(db)
                }

                // 2. 推送待发事件
                val flushOutcome = flushOutbox(db, api)
                if (flushOutcome.isUnauthorized) {
                    throw APIException(401, "设备凭据已失效")
                }
                if (flushOutcome.hasPushedInstallment) {
                    if (refreshedMetadata) {
                        refreshInstallments(api)
                    } else {
                        refreshAll(api, force = true)
                    }
                    lastMetadataRefreshTime = System.currentTimeMillis()
                } else if (!refreshedMetadata && (force || (now - lastMetadataRefreshTime) > METADATA_TTL_MS)) {
                    refreshAll(api, force = true)
                    lastMetadataRefreshTime = System.currentTimeMillis()
                }

                // 3. 增量游标拉取 (P0-1 & P0-2)
                val storedCursor = normalizeCursor(getStoredCursor())
                if (storedCursor.isNullOrBlank()) {
                    // 首次全量拉取：分页遍历直至完全同步
                    var offset = 0
                    val batchLimit = 200
                    var pages = 0
                    val maxPages = 100
                    var maxCursorCandidate: String? = null
                    var fullSyncCompleted = false
                    val remoteServerIds = HashSet<Long>()

                    while (pages < maxPages) {
                        val meta = ResponseMeta()
                        val batch = api.fetchTransactions(
                            limit = batchLimit,
                            offset = if (offset > 0) offset else null,
                            includeDeleted = true,
                            meta = meta
                        )
                        pages++
                        if (batch.isEmpty()) {
                            fullSyncCompleted = true
                            break
                        }

                        mergeTransactions(db, batch)
                        remoteServerIds += batch.map { it.id }

                        // P3：响应头是 UTC，行时间戳可能是 +08:00；先统一成固定宽度 UTC
                        // 再比较，避免同一时刻被字符串比较误判，导致游标推进偏慢。
                        val rowMax = batch.mapNotNull {
                            normalizeCursor(it.updatedAt ?: it.deletedAt ?: it.createdAt)
                        }.maxOrNull()
                        val batchMax = maxCursorOf(meta.syncCursor, rowMax)
                        if (batchMax != null && (maxCursorCandidate == null || batchMax > maxCursorCandidate)) {
                            maxCursorCandidate = batchMax
                        }

                        // P1-6：只有「不满一页」才代表拉取完成；
                        // 最后一页恰好等于 maxPages 时不能因为 pages 计数而误报超限。
                        if (batch.size < batchLimit) {
                            fullSyncCompleted = true
                            break
                        }
                        offset += batch.size
                    }

                    if (!fullSyncCompleted) {
                        throw IllegalStateException("全量同步超过最大页数限制 ($maxPages)，终止游标推进以避免数据不完整")
                    }

                    // P0-2：完整拉取成功后才对账，删除服务端已不存在的已同步行；
                    // 待同步行（PENDING_CREATE/UPDATE/DELETE）与本地新增行必须保留。
                    reconcileFullSync(db, remoteServerIds)

                    if (!maxCursorCandidate.isNullOrBlank()) {
                        saveCursor(maxCursorCandidate)
                    }
                } else {
                    // 增量拉取 (P0-2)：分页遍历直至拉完全部变更，防止超过 500 条静默漏拉
                    var offset = 0
                    val batchLimit = 500
                    var pages = 0
                    val maxPages = 50
                    var maxCursorCandidate: String? = null
                    var incrementalCompleted = false

                    while (pages < maxPages) {
                        val meta = ResponseMeta()
                        val batch = api.fetchTransactions(
                            since = storedCursor,
                            includeDeleted = true,
                            limit = batchLimit,
                            offset = if (offset > 0) offset else null,
                            meta = meta
                        )
                        pages++
                        if (batch.isEmpty()) {
                            incrementalCompleted = true
                            break
                        }

                        mergeTransactions(db, batch)

                        // P3：响应头是 UTC，行时间戳可能是 +08:00；先统一成固定宽度 UTC
                        // 再比较，避免同一时刻被字符串比较误判，导致游标推进偏慢。
                        val rowMax = batch.mapNotNull {
                            normalizeCursor(it.updatedAt ?: it.deletedAt ?: it.createdAt)
                        }.maxOrNull()
                        val batchMax = maxCursorOf(meta.syncCursor, rowMax)
                        if (batchMax != null && (maxCursorCandidate == null || batchMax > maxCursorCandidate)) {
                            maxCursorCandidate = batchMax
                        }

                        // 增量首页会额外注入 purge 墓碑；墓碑不占服务端 offset，
                        // 但真实软删行仍占 offset。两者 deleted_at 都非空，无法区分，
                        // 因此按服务端原始页大小判断终止与推进（limit 只作用于数据库行）。
                        val nextOffset = nextTransactionOffset(offset, batch.size, batchLimit)
                        if (nextOffset == null) {
                            incrementalCompleted = true
                            break
                        }
                        offset = nextOffset
                    }

                    if (!incrementalCompleted) {
                        throw IllegalStateException("增量同步超过最大页数限制 ($maxPages)，终止游标推进以避免漏拉")
                    }

                    if (!maxCursorCandidate.isNullOrBlank() && maxCursorCandidate > storedCursor) {
                        saveCursor(maxCursorCandidate)
                    }
                }

                // 4. 清理超过 7 天的发件箱死信（与主库策略对齐）
                val sevenDaysAgo = Instant.now().minus(java.time.Duration.ofDays(7)).toString()
                db.outboxDao().cleanExpiredFailedEvents(sevenDaysAgo)

                // 5. 冷启动首次记忆预热（仅从非自动记账历史流水中提取高频手动规则）
                appContext?.let { ctx ->
                    if (!AutoLedgerCategoryMemory.isWarmupDone(ctx)) {
                        AutoLedgerCategoryMemory.warmupFromManualHistoryIfEmpty(
                            context = ctx,
                            transactions = db.transactionDao().getAllTransactions()
                        )
                    }
                }

                !flushOutcome.hasTransientFailure
            }.also { res ->
                val ex = res.exceptionOrNull()
                if (ex is CancellationException) throw ex
            }
        }
    }

    /**
     * 增量账目分页的下一页 offset；返回 null 表示已到最后一页。
     *
     * 服务端 `limit` 只作用于数据库行；purge 墓碑是在结果之后额外追加的，
     * 不占 offset。真实软删行虽然 `deleted_at` 非空，但仍然占 offset。
     * 客户端无法仅凭 `deleted_at` 区分两者，所以终止条件必须用原始批次大小，
     * 推进量固定为页大小。墓碑把短页撑到满页时最多多一次空页请求，不会跳行。
     */
    internal fun nextTransactionOffset(currentOffset: Int, batchSize: Int, batchLimit: Int): Int? =
        if (batchSize < batchLimit) null else currentOffset + batchLimit

    /** 固定宽度的 UTC 游标格式；同一时刻的 `+08:00` 与 `Z` 形式会归一成同一字符串。 */
    private val cursorFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'")
            .withZone(ZoneOffset.UTC)

    /**
     * P3：把 RFC3339 游标统一成固定宽度 UTC。
     *
     * 服务端 `X-Sync-Cursor` 是 UTC（Z），账本行时间戳可能是服务器本地时区（+08:00）。
     * 直接做字符串比较会把 `10:00+08:00` 误判为晚于 `02:30Z`，导致游标推进偏慢、
     * 同一批记录被反复拉取。统一成 UTC 且固定 9 位小数后，字典序即时间序。
     * 无法解析的游标原样返回，交给服务端 400 暴露问题，不静默丢弃。
     */
    internal fun normalizeCursor(value: String?): String? {
        val text = normalizedText(value) ?: return null
        val instant = parseInstantOrNull(text) ?: return text
        return cursorFormatter.format(instant)
    }

    /** 返回若干个游标中真实时刻最大的一个（已归一化为 UTC）。 */
    internal fun maxCursorOf(vararg values: String?): String? =
        values.mapNotNull { normalizeCursor(it) }.maxOrNull()

    private fun normalizedText(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseInstantOrNull(value: String?): Instant? {
        val text = normalizedText(value) ?: return null
        return runCatching { Instant.parse(text) }.getOrNull()
            ?: runCatching { java.time.OffsetDateTime.parse(text).toInstant() }.getOrNull()
    }

    private fun sameInstant(a: String?, b: String?): Boolean {
        val left = normalizedText(a)
        val right = normalizedText(b)
        if (left == null || right == null) return left == right
        val leftInstant = parseInstantOrNull(left)
        val rightInstant = parseInstantOrNull(right)
        return if (leftInstant != null && rightInstant != null) {
            leftInstant == rightInstant
        } else {
            left == right
        }
    }

    /**
     * P0-1：比较本地行与远端/请求内容是否等价。
     * 只比较用户可编辑字段；installmentRemainMonths、source、updatedAt 等
     * 服务端派生字段一律忽略，避免把幂等重放误判为「本地有新编辑」。
     */
    internal fun transactionsHaveSameContent(local: Transaction, remote: Transaction): Boolean {
        if (local.amount != remote.amount) return false
        val localCurrency = CurrencyCatalog.normalizeCode(local.currency)
        val remoteCurrency = CurrencyCatalog.normalizeCode(remote.currency)
        if (localCurrency != remoteCurrency) return false
        val localOrig = if (local.originalAmount > 0L) local.originalAmount else if (localCurrency == "CNY") local.amount else 0L
        val remoteOrig = if (remote.originalAmount > 0L) remote.originalAmount else if (remoteCurrency == "CNY") remote.amount else 0L
        if (localOrig != remoteOrig) return false
        if (localCurrency != "CNY" && abs(local.exchangeRate - remote.exchangeRate) > 1e-5) return false
        if (normalizedText(local.type)?.lowercase() != normalizedText(remote.type)?.lowercase()) return false
        if (normalizedText(local.category) != normalizedText(remote.category)) return false
        if (normalizedText(local.title) != normalizedText(remote.title)) return false
        if (normalizedText(local.note) != normalizedText(remote.note)) return false
        if (normalizedText(local.paymentMethod) != normalizedText(remote.paymentMethod)) return false
        if (!sameInstant(local.occurredAt, remote.occurredAt)) return false
        if (local.wishId != remote.wishId) return false

        val localInstallment = local.isInstallment == true
        val remoteInstallment = remote.isInstallment == true
        if (localInstallment != remoteInstallment) return false
        if (localInstallment) {
            if (normalizedText(local.installmentChannelCode) != normalizedText(remote.installmentChannelCode)) return false
            if (local.installmentTotalAmount != remote.installmentTotalAmount) return false
            if (local.installmentMonths != remote.installmentMonths) return false
            if (local.installmentMonthlyPay != remote.installmentMonthlyPay) return false
            if (local.repaymentDay != remote.repaymentDay) return false
        }
        return true
    }

    /**
     * P0-1：把幂等重放命中的 CREATE 事件升级为 UPDATE。
     * 载荷沿用本地最新内容，确保服务端最终被推进到本地状态。
     */
    private suspend fun promoteCreateToUpdate(
        db: LedgerDatabase,
        createEvent: LedgerOutboxEventEntity,
        serverId: Long,
        payload: String
    ) {
        db.outboxDao().deleteByEventId(createEvent.eventId)
        db.outboxDao().insert(
            LedgerOutboxEventEntity(
                eventId = UUID.randomUUID().toString(),
                action = "UPDATE",
                payload = payload,
                localTargetId = createEvent.localTargetId,
                serverTargetId = serverId,
                clientRequestId = UUID.randomUUID().toString(),
                sequence = db.outboxDao().getNextSequence(),
                enqueuedAt = Instant.now().toString()
            )
        )
    }

    /**
     * 权威 UPSERT 合并（P0-2, P1-4, P2-11）：
     * 1. 远端 Tombstone（软删除）：仅在本地无待同步修改时执行删除；
     * 2. 远端活跃行：若本地已标记为待删除 (PENDING_DELETE)，绝对不可被远端复活；
     * 3. 本地待同步新建 (PENDING_CREATE) 行通过 client_request_id 与远端对齐：
     *    内容一致则原地绑定 serverId 并清理 CREATE；内容不一致说明本地有更新，
     *    保留本地内容并将 CREATE 升级为 UPDATE；
     * 4. 本地待同步更新优先，否则原地 UPSERT 避免重新生成 localId。
     */
    internal suspend fun mergeTransactions(db: LedgerDatabase, remote: List<Transaction>) {
        if (remote.isEmpty()) return

        val activeRemote = remote.filter { it.deletedAt.isNullOrBlank() }.distinctBy { it.id }
        val softDeleted = remote.filter { !it.deletedAt.isNullOrBlank() }.distinctBy { it.id }

        // P0-1：索引查询与后续写入必须处于同一事务，避免合并期间新入队/新编辑被旧索引覆盖。
        db.withTransaction {
            val localIndex = db.transactionDao().getTransactionSyncIndex()
                .mapNotNull { it.serverId?.let { sid -> sid to it } }
                .toMap()

            // P1-4: 建立本地 PENDING_CREATE 的 client_request_id 第二索引
            val activeCreateEvents = db.outboxDao().getActiveCreateEvents()
            val pendingCreateByCrid = activeCreateEvents.associateBy { it.clientRequestId }

            // 1. 处理服务端 Tombstone 软删除
            for (del in softDeleted) {
                val existing = localIndex[del.id]
                if (existing != null && existing.syncStatus != "SYNCED") {
                    // 本地有待同步修改或本地已处于 PENDING_DELETE，不打乱本地状态
                    continue
                }
                db.transactionDao().deleteByServerId(del.id)
            }

            // 2. 原地 UPSERT 活跃条目
            val toUpsert = mutableListOf<CachedTransactionEntity>()
            for (item in activeRemote) {
                val existing = localIndex[item.id]
                if (existing != null) {
                    if (existing.syncStatus == "PENDING_DELETE") {
                        // P2-11: 本地已标记待删除，严禁被远端拉取复活
                        continue
                    }
                    if (existing.syncStatus != "SYNCED") {
                        // 本地待同步行优先，避免远端旧状态覆盖
                        continue
                    }
                    toUpsert += item.toCacheEntity(localId = existing.localId)
                    continue
                }

                // P1-4 / P0-1: 若 server_id 未命中，检查 client_request_id 是否命中本地 PENDING_CREATE
                val crid = item.clientRequestId
                val matchedCreate = if (!crid.isNullOrBlank()) pendingCreateByCrid[crid] else null
                if (matchedCreate != null) {
                    val localEntity = db.transactionDao().getTransactionByLocalId(matchedCreate.localTargetId)
                    if (localEntity == null) {
                        // 本地行已被删除，CREATE 事件不再有目标；远端记录按全新行落库
                        db.outboxDao().deleteByEventId(matchedCreate.eventId)
                        toUpsert += item.toCacheEntity(localId = 0)
                        continue
                    }
                    if (localEntity.syncStatus == "PENDING_DELETE") {
                        // 本地已删除：只绑定 serverId 供 DELETE 事件定位，绝不复活
                        db.transactionDao().bindServerId(localEntity.localId, item.id)
                        db.outboxDao().bindServerId(localEntity.localId, item.id)
                        db.outboxDao().deleteByEventId(matchedCreate.eventId)
                        continue
                    }
                    if (localEntity.syncStatus != "SYNCED" &&
                        !transactionsHaveSameContent(localEntity.toDomainModel(), item)
                    ) {
                        // P0-1：CREATE 飞行期间本地又被编辑，远端只是旧载荷的落库结果。
                        // 保留本地内容，绑定 serverId 并把 CREATE 升级为 UPDATE。
                        db.transactionDao().bindServerId(localEntity.localId, item.id)
                        db.transactionDao().updateSyncStatus(localEntity.localId, "PENDING_UPDATE")
                        promoteCreateToUpdate(db, matchedCreate, item.id, matchedCreate.payload)
                    } else {
                        toUpsert += item.toCacheEntity(localId = matchedCreate.localTargetId)
                        db.outboxDao().deleteByEventId(matchedCreate.eventId)
                        db.outboxDao().bindServerId(matchedCreate.localTargetId, item.id)
                    }
                    continue
                }

                // 远端全新记录
                toUpsert += item.toCacheEntity(localId = 0)
            }
            if (toUpsert.isNotEmpty()) {
                db.transactionDao().insertAll(toUpsert)
            }
        }
    }

    /**
     * P0-2：全量同步收口。
     *
     * 仅删除「远端完整列表里不存在」且本地已 SYNCED 的行；
     * PENDING_CREATE（server_id 为空）、PENDING_UPDATE、PENDING_DELETE 一律保留，
     * 避免把尚未上传的本地修改当成幽灵数据清掉。
     */
    internal suspend fun reconcileFullSync(db: LedgerDatabase, remoteServerIds: Set<Long>) {
        db.withTransaction {
            val staleServerIds = db.transactionDao().getSyncedServerIds()
                .filterNot { it in remoteServerIds }
            // SQLite 绑定变量有上限，分批删除，避免大账号全量同步时触发 SQLITE_TOOBIG。
            staleServerIds.chunked(500).forEach { chunk ->
                db.transactionDao().deleteSyncedByServerIds(chunk)
            }
        }
    }

    /**
     * 自愈此前因「分类不存在于分类字典」（旧版自动记账误把含「红包/利息」的支出判成「薪资」，
     * 或自定义字典更新、旧版 UPDATE 省略默认 type 字段）而进入死信的发件箱事件。
     *
     * 仅在能产出「不同且合法的载荷」时才重置回待投递队列，避免对仍被服务端拒绝的事件陷入无限循环。
     */
    internal suspend fun repairCategoryFailedEvents(db: LedgerDatabase): Int {
        val failed = db.outboxDao().getFailedEvents()
            .filter {
                (it.action == "CREATE" || it.action == "UPDATE") &&
                    it.lastError?.contains("分类不存在于分类字典") == true
            }
        if (failed.isEmpty()) return 0

        var repairedCount = 0
        for (event in failed) {
            val req = runCatching {
                json.decodeFromString<CreateTransactionRequest>(event.payload)
            }.getOrNull() ?: continue

            val repairedCategory = resolveCategoryForScope(
                type = req.type,
                text = "${req.title} ${req.note.orEmpty()}",
                preferredCategory = req.category
            )
            val repairedReq = req.copy(category = repairedCategory)
            val repairedPayload = json.encodeToString(repairedReq)

            if (repairedCategory == req.category && repairedPayload == event.payload) {
                continue
            }

            db.withTransaction {
                val latest = db.outboxDao().findEventById(event.eventId) ?: return@withTransaction
                if (latest.failedAt == null || latest.payload != event.payload) return@withTransaction

                if (repairedCategory != req.category) {
                    db.transactionDao().updateCategory(event.localTargetId, repairedCategory)
                }
                db.outboxDao().updatePayload(event.eventId, repairedPayload)
                db.outboxDao().resetEventToPending(event.eventId)
                if (event.action == "CREATE") {
                    // 顺手清理旧版编辑失败 CREATE 时留下的 serverTargetId == null 孤儿 UPDATE
                    db.outboxDao().findEventByTarget(event.localTargetId, "UPDATE")?.let { stray ->
                        if (stray.serverTargetId == null) {
                            db.outboxDao().deleteByEventId(stray.eventId)
                        }
                    }
                }
                repairedCount++
            }
        }
        return repairedCount
    }

    /**
     * 排空发件箱（P0-1, P0-4, P0-6, P1-2）：
     * 严格按入队序列 (sequence ASC) 发送；
     * 写入完成在 Room 事务内重新比对事件载荷（Check-Then-Act），杜绝同步期间编辑静默丢弃；
     * 对「分类不存在于分类字典」400 错误拉取最新服务端分类字典后重映射并重试一次；
     * 对网络与 5xx 故障实施退避重试，其余 4xx 错误进入死信。
     */
    internal suspend fun flushOutbox(db: LedgerDatabase, api: APIClient): FlushOutcome = flushOutbox(
        db = db,
        createTransaction = { req, meta -> api.createTransaction(req, meta = meta) },
        updateTransaction = { id, req -> api.updateTransaction(id, req) },
        deleteTransaction = { id -> api.deleteTransaction(id) },
        fetchCategories = { api.fetchCategories() }
    )

    internal suspend fun flushOutbox(
        db: LedgerDatabase,
        createTransaction: suspend (CreateTransactionRequest, ResponseMeta) -> Transaction,
        updateTransaction: suspend (Long, CreateTransactionRequest) -> Transaction,
        deleteTransaction: suspend (Long) -> Unit,
        fetchCategories: suspend () -> List<CategoryOption>
    ): FlushOutcome = flushMutex.withLock {
        val events = db.outboxDao().getAllPendingEvents()
        var hasPushed = false
        var hasPushedInstallment = false
        var hasTransientFailure = false
        var isUnauthorized = false
        val now = Instant.now()

        for (event in events) {
            try {
                when (event.action) {
                    "CREATE" -> {
                        val req = json.decodeFromString<CreateTransactionRequest>(event.payload)
                        if (req.isInstallment == true) hasPushedInstallment = true
                        var sentPayload = event.payload
                        val createMeta = ResponseMeta()
                        val created = try {
                            createTransaction(req, createMeta)
                        } catch (e: APIException) {
                            if (e.code == 410) {
                                // OPT-08：client_request_id 命中服务端已软删记录（墓碑）
                                db.withTransaction {
                                    db.transactionDao().deleteByLocalId(event.localTargetId)
                                    db.outboxDao().deleteByLocalTarget(event.localTargetId)
                                }
                                hasPushed = true
                                continue
                            }
                            if (isCategoryNotInDictionaryError(e)) {
                                val healed = tryHealCategoryMismatch(
                                    db = db,
                                    event = event,
                                    originalReq = req,
                                    fetchCategories = fetchCategories
                                )
                                if (healed != null) {
                                    sentPayload = healed.second
                                    createTransaction(healed.first, createMeta)
                                } else {
                                    throw e
                                }
                            } else {
                                throw e
                            }
                        }
                        if (created.deletedAt != null) {
                            db.withTransaction {
                                db.transactionDao().deleteByLocalId(event.localTargetId)
                                db.outboxDao().deleteByLocalTarget(event.localTargetId)
                            }
                            hasPushed = true
                            continue
                        }
                        db.withTransaction {
                            val latest = db.outboxDao().findActiveEventById(event.eventId)
                            if (latest == null) {
                                // 飞行期间事件已被取消或移除，仍绑定 serverId 到本地行防孤立
                                val localEntity = db.transactionDao().getTransactionByLocalId(event.localTargetId)
                                if (localEntity != null) {
                                    db.transactionDao().bindServerId(event.localTargetId, created.id)
                                    db.outboxDao().bindServerId(event.localTargetId, created.id)
                                }
                                return@withTransaction
                            }
                            val localEntity = db.transactionDao().getTransactionByLocalId(event.localTargetId)
                            if (localEntity?.syncStatus == "PENDING_DELETE") {
                                // 删除竞态：绑定 serverId 供 DELETE 事件定位，绝不把本地行复活为 SYNCED
                                db.transactionDao().bindServerId(event.localTargetId, created.id)
                                db.outboxDao().bindServerId(event.localTargetId, created.id)
                                db.outboxDao().deleteByEventId(event.eventId)
                                return@withTransaction
                            }
                            if (latest.payload != sentPayload) {
                                // P0-1 竞态保护：飞行期间用户再次编辑了该条目
                                db.transactionDao().bindServerId(event.localTargetId, created.id)
                                db.transactionDao().updateSyncStatus(event.localTargetId, "PENDING_UPDATE")
                                db.outboxDao().bindServerId(event.localTargetId, created.id)
                                promoteCreateToUpdate(db, latest, created.id, latest.payload)
                            } else if (localEntity != null &&
                                localEntity.syncStatus != "SYNCED" &&
                                (createMeta.isIdempotentReplay || !transactionsHaveSameContent(localEntity.toDomainModel(), created))
                            ) {
                                if (!transactionsHaveSameContent(localEntity.toDomainModel(), created)) {
                                    db.transactionDao().bindServerId(event.localTargetId, created.id)
                                    db.transactionDao().updateSyncStatus(event.localTargetId, "PENDING_UPDATE")
                                    db.outboxDao().bindServerId(event.localTargetId, created.id)
                                    promoteCreateToUpdate(db, latest, created.id, latest.payload)
                                } else {
                                    db.transactionDao().markSynced(event.localTargetId, created.id, created.updatedAt)
                                    db.outboxDao().bindServerId(event.localTargetId, created.id)
                                    db.outboxDao().deleteByEventId(event.eventId)
                                }
                            } else {
                                db.transactionDao().markSynced(event.localTargetId, created.id, created.updatedAt)
                                db.outboxDao().bindServerId(event.localTargetId, created.id)
                                db.outboxDao().deleteByEventId(event.eventId)
                            }
                        }
                        hasPushed = true
                    }
                    "UPDATE" -> {
                        var serverId = event.serverTargetId
                        if (serverId == null || serverId <= 0) {
                            serverId = db.transactionDao().getTransactionByLocalId(event.localTargetId)?.serverId
                        }
                        if (serverId != null && serverId > 0) {
                            val req = json.decodeFromString<CreateTransactionRequest>(event.payload)
                            if (req.isInstallment != null || req.clearInstallment) hasPushedInstallment = true
                            var sentPayload = event.payload
                            val updated = try {
                                updateTransaction(serverId, req)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if ((e as? APIException)?.code == 404) {
                                    // P1-2: 远端该记录已不存在，清理本地行与事件避免永久卡死
                                    db.withTransaction {
                                        db.transactionDao().deleteByLocalId(event.localTargetId)
                                        db.outboxDao().deleteByEventId(event.eventId)
                                    }
                                    hasPushed = true
                                    continue
                                }
                                if (isCategoryNotInDictionaryError(e)) {
                                    val healed = tryHealCategoryMismatch(
                                        db = db,
                                        event = event,
                                        originalReq = req,
                                        fetchCategories = fetchCategories
                                    )
                                    if (healed != null) {
                                        sentPayload = healed.second
                                        updateTransaction(serverId, healed.first)
                                    } else {
                                        throw e
                                    }
                                } else {
                                    throw e
                                }
                            }
                            db.withTransaction {
                                val latest = db.outboxDao().findActiveEventById(event.eventId)
                                if (latest == null) {
                                    return@withTransaction
                                }
                                if (latest.payload != sentPayload) {
                                    // P0-1 竞态保护：飞行期间用户再次编辑了该条目
                                    return@withTransaction
                                }
                                db.transactionDao().markSynced(event.localTargetId, serverId, updated.updatedAt)
                                db.outboxDao().deleteByEventId(event.eventId)
                            }
                            hasPushed = true
                        } else {
                            // 仍在等待 CREATE 事件完成绑定，跳过本次处理
                            continue
                        }
                    }
                    "DELETE" -> {
                        val existingEntity = db.transactionDao().getTransactionByLocalId(event.localTargetId)
                        if (existingEntity?.isInstallment == true || existingEntity?.source == "installment_repay") {
                            hasPushedInstallment = true
                        }
                        var serverId = event.serverTargetId
                        if (serverId == null || serverId <= 0) {
                            serverId = existingEntity?.serverId
                        }
                        if (serverId != null && serverId > 0) {
                            try {
                                deleteTransaction(serverId)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if ((e as? APIException)?.code != 404) {
                                    throw e
                                }
                            }
                            db.withTransaction {
                                db.transactionDao().deleteByServerId(serverId)
                                db.outboxDao().deleteByEventId(event.eventId)
                            }
                            hasPushed = true
                        } else {
                            db.withTransaction {
                                db.transactionDao().deleteByLocalId(event.localTargetId)
                                db.outboxDao().deleteByEventId(event.eventId)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when (handleOutboxExceptionInternal(db, event, e, now)) {
                    OutboxErrorResult.STOP_UNAUTHORIZED -> {
                        isUnauthorized = true
                        break
                    }
                    OutboxErrorResult.TRANSIENT_RETRY -> {
                        hasTransientFailure = true
                    }
                    OutboxErrorResult.PERMANENT_FAILURE -> Unit
                }
            }
        }
        return@withLock FlushOutcome(
            hasPushed = hasPushed,
            hasTransientFailure = hasTransientFailure,
            isUnauthorized = isUnauthorized,
            hasPushedInstallment = hasPushedInstallment
        )
    }

    private suspend fun tryHealCategoryMismatch(
        db: LedgerDatabase,
        event: LedgerOutboxEventEntity,
        originalReq: CreateTransactionRequest,
        fetchCategories: suspend () -> List<CategoryOption>
    ): Pair<CreateTransactionRequest, String>? {
        val fetched = runCatching { fetchCategories() }.getOrNull()
        if (!fetched.isNullOrEmpty()) {
            applyFetchedCategories(fetched)
        }
        val scope = if (originalReq.type == "income") "income" else "expense"
        val validList = fetched
            ?.filter { it.scope == scope }
            ?.map { it.name.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
            ?: currentCategoriesForType(scope)

        val healedCategory = resolveCategoryForScope(
            type = scope,
            text = "${originalReq.title} ${originalReq.note.orEmpty()}",
            preferredCategory = originalReq.category,
            validCategories = validList
        )
        val healedReq = originalReq.copy(category = healedCategory)
        val healedPayload = json.encodeToString(healedReq)

        if (healedCategory == originalReq.category && healedPayload == event.payload) {
            return null
        }

        db.withTransaction {
            val latest = db.outboxDao().findActiveEventById(event.eventId)
            if (latest != null && latest.payload == event.payload) {
                if (healedCategory != originalReq.category) {
                    db.transactionDao().updateCategory(event.localTargetId, healedCategory)
                }
                db.outboxDao().updatePayload(event.eventId, healedPayload)
            }
        }
        return healedReq to healedPayload
    }

    private enum class OutboxErrorResult { STOP_UNAUTHORIZED, PERMANENT_FAILURE, TRANSIENT_RETRY }

    internal suspend fun handleOutboxException(
        db: LedgerDatabase,
        event: LedgerOutboxEventEntity,
        e: Exception,
        now: Instant = Instant.now()
    ): Boolean {
        val res = handleOutboxExceptionInternal(db, event, e, now)
        return res == OutboxErrorResult.TRANSIENT_RETRY
    }

    private suspend fun handleOutboxExceptionInternal(
        db: LedgerDatabase,
        event: LedgerOutboxEventEntity,
        e: Exception,
        now: Instant
    ): OutboxErrorResult {
        val code = (e as? APIException)?.code ?: -1
        val errorMsg = e.message ?: "Unknown sync error"

        if (code == 401) {
            return OutboxErrorResult.STOP_UNAUTHORIZED
        }

        val isPermanentClientError = code in 400..499 && code != 408 && code != 429
        val exhausted = event.retryCount + 1 >= MAX_RETRY

        return if (isPermanentClientError || exhausted) {
            val formatted = buildString {
                if (code > 0 && !errorMsg.startsWith("[$code]")) append("[$code] ")
                append(errorMsg)
                if (exhausted && !isPermanentClientError) append("（已重试 $MAX_RETRY 次）")
            }
            db.outboxDao().markPermanentFailure(event.eventId, now.toString(), formatted)
            OutboxErrorResult.PERMANENT_FAILURE
        } else {
            val backoffSeconds = calculateExponentialBackoff(event.retryCount)
            val nextRetryTime = now.plusSeconds(backoffSeconds).toString()
            db.outboxDao().scheduleRetry(event.eventId, nextRetryTime, errorMsg)
            OutboxErrorResult.TRANSIENT_RETRY
        }
    }

    private fun calculateExponentialBackoff(retryCount: Int): Long {
        val baseSeconds = 5L
        val multiplier = 1L shl minOf(retryCount, 6)
        return minOf(baseSeconds * multiplier, 900L)
    }

    suspend fun refreshAll(
        apiClient: APIClient,
        force: Boolean = false
    ) = refreshAll(
        fetchCategories = { apiClient.fetchCategories() },
        fetchCreditChannels = { apiClient.fetchCreditChannels() },
        fetchInstallments = { apiClient.fetchInstallmentPlans() },
        fetchSummary = { apiClient.fetchInstallmentSummary() },
        fetchUpcoming = { apiClient.fetchUpcomingInstallmentItems() },
        fetchCategoryRules = { apiClient.fetchCategoryRules() },
        fetchExchangeRates = { apiClient.fetchExchangeRates() },
        force = force
    )

    internal suspend fun refreshAll(
        fetchCategories: suspend () -> List<CategoryOption>,
        fetchCreditChannels: suspend () -> List<CreditChannel>,
        fetchInstallments: (suspend () -> List<InstallmentPlanItemSummary>)? = null,
        fetchSummary: (suspend () -> InstallmentSummary)? = null,
        fetchUpcoming: (suspend () -> List<UpcomingInstallmentItem>)? = null,
        fetchCategoryRules: (suspend () -> List<CategoryRule>)? = null,
        fetchExchangeRates: (suspend () -> ExchangeRatesResponse)? = null,
        force: Boolean = false
    ) = withContext(Dispatchers.IO) {
        if (initialized && !force) {
            return@withContext
        }

        coroutineScope {
            val categoriesDeferred = async { runCatching { fetchCategories() } }
            val channelsDeferred = async { runCatching { fetchCreditChannels() } }
            val installmentsDeferred = async { if (fetchInstallments != null) runCatching { fetchInstallments() } else null }
            val summaryDeferred = async { if (fetchSummary != null) runCatching { fetchSummary() } else null }
            val upcomingDeferred = async { if (fetchUpcoming != null) runCatching { fetchUpcoming() } else null }
            val rulesDeferred = async { if (fetchCategoryRules != null) runCatching { fetchCategoryRules() } else null }
            val ratesDeferred = async { if (fetchExchangeRates != null) runCatching { fetchExchangeRates() } else null }

            val categoriesResult = categoriesDeferred.await()
            categoriesResult.getOrNull()?.let { allCats ->
                applyFetchedCategories(allCats)
            }

            val channelsResult = channelsDeferred.await()
            channelsResult.getOrNull()?.let { channels ->
                _snapshot.update { it.copy(creditChannels = channels) }
            }

            val plansResult = installmentsDeferred.await()
            val plans = plansResult?.getOrNull() ?: _snapshot.value.installmentPlans
            val summary = summaryDeferred.await()?.getOrNull() ?: _snapshot.value.installmentSummary
            val upcoming = upcomingDeferred.await()?.getOrNull() ?: _snapshot.value.upcomingInstallmentItems
            _snapshot.update {
                it.copy(
                    installmentPlans = plans,
                    installmentSummary = summary,
                    upcomingInstallmentItems = upcoming
                )
            }

            rulesDeferred.await()?.getOrNull()?.let { rules ->
                AutoLedgerCategoryMemory.mergeRemoteRules(appContext, rules)
            }

            ratesDeferred.await()?.getOrNull()?.let { ratesResp ->
                if (ratesResp.rates.isNotEmpty()) {
                    val merged = CurrencyCatalog.DEFAULT_RATES_TO_CNY.toMutableMap()
                    ratesResp.rates.forEach { (k, v) ->
                        val code = CurrencyCatalog.normalizeCode(k)
                        if (v.isFinite() && v > 0.0) {
                            merged[code] = v
                        }
                    }
                    merged["CNY"] = 1.0
                    _snapshot.update {
                        it.copy(
                            exchangeRates = merged,
                            exchangeRatesUpdatedAt = ratesResp.updatedAt ?: it.exchangeRatesUpdatedAt
                        )
                    }
                    saveCachedExchangeRatesToPrefs(merged, ratesResp.updatedAt)
                }
            }

            if (categoriesResult.isSuccess) initialized = true

            if (categoriesResult.isFailure && channelsResult.isFailure && (plansResult == null || plansResult.isFailure)) {
                throw categoriesResult.exceptionOrNull()
                    ?: channelsResult.exceptionOrNull()
                    ?: plansResult?.exceptionOrNull()
                    ?: IllegalStateException("账本数据拉取失败")
            }
        }
    }

    suspend fun refreshInstallments(apiClient: APIClient) = withContext(Dispatchers.IO) {
        coroutineScope {
            val channelsDeferred = async { runCatching { apiClient.fetchCreditChannels() }.getOrNull() }
            val plansDeferred = async { runCatching { apiClient.fetchInstallmentPlans() }.getOrNull() }
            val summaryDeferred = async { runCatching { apiClient.fetchInstallmentSummary() }.getOrNull() }
            val upcomingDeferred = async { runCatching { apiClient.fetchUpcomingInstallmentItems() }.getOrNull() }

            val channels = channelsDeferred.await()
            val plans = plansDeferred.await()
            val summary = summaryDeferred.await()
            val upcoming = upcomingDeferred.await()

            _snapshot.update {
                it.copy(
                    creditChannels = channels ?: it.creditChannels,
                    installmentPlans = plans ?: it.installmentPlans,
                    installmentSummary = summary ?: it.installmentSummary,
                    upcomingInstallmentItems = upcoming ?: it.upcomingInstallmentItems
                )
            }
        }
    }

    suspend fun createCreditChannel(
        name: String,
        repaymentDay: Int,
        code: String? = null,
        apiClient: APIClient = getApiClient()
    ): CreditChannel = withContext(Dispatchers.IO) {
        val created = apiClient.createCreditChannel(
            CreateCreditChannelRequest(
                code = code?.trim()?.takeIf { it.isNotEmpty() },
                name = name.trim(),
                repaymentDay = repaymentDay
            )
        )
        refreshInstallments(apiClient)
        created
    }

    suspend fun updateCreditChannel(
        id: Long,
        name: String,
        repaymentDay: Int,
        code: String? = null,
        apiClient: APIClient = getApiClient()
    ): CreditChannel = withContext(Dispatchers.IO) {
        val updated = apiClient.updateCreditChannel(
            id,
            UpdateCreditChannelRequest(
                code = code?.trim()?.takeIf { it.isNotEmpty() },
                name = name.trim(),
                repaymentDay = repaymentDay
            )
        )
        refreshInstallments(apiClient)
        updated
    }

    suspend fun deleteCreditChannel(
        id: Long,
        apiClient: APIClient = getApiClient()
    ) = withContext(Dispatchers.IO) {
        apiClient.deleteCreditChannel(id)
        refreshInstallments(apiClient)
    }

    suspend fun refreshCategoriesOnly(apiClient: APIClient = getApiClient()) = withContext(Dispatchers.IO) {
        val allCats = apiClient.fetchCategories()
        applyFetchedCategories(allCats)
    }

    suspend fun createCategory(
        req: CreateCategoryRequest,
        apiClient: APIClient = getApiClient()
    ): CategoryOption = withContext(Dispatchers.IO) {
        val created = apiClient.createCategory(req)
        refreshCategoriesOnly(apiClient)
        created
    }

    suspend fun updateCategory(
        id: Long,
        req: UpdateCategoryRequest,
        apiClient: APIClient = getApiClient()
    ): CategoryOption = withContext(Dispatchers.IO) {
        val updated = apiClient.updateCategory(id, req)
        refreshCategoriesOnly(apiClient)
        updated
    }

    suspend fun deleteCategory(
        id: Long,
        migrateTo: String? = null,
        apiClient: APIClient = getApiClient()
    ) = withContext(Dispatchers.IO) {
        apiClient.deleteCategory(id, migrateTo)
        refreshCategoriesOnly(apiClient)
    }

    suspend fun upsertCategoryRule(
        req: UpsertCategoryRuleRequest,
        apiClient: APIClient = getApiClient()
    ): CategoryRule = withContext(Dispatchers.IO) {
        val saved = apiClient.upsertCategoryRule(req)
        AutoLedgerCategoryMemory.mergeRemoteRules(appContext, listOf(saved))
        saved
    }

    suspend fun deleteCategoryRule(
        rule: com.looseleaf.feature.ledger.service.LearnedCategoryRule,
        apiClient: APIClient = getApiClient()
    ) = withContext(Dispatchers.IO) {
        val sid = rule.serverId
        if (sid != null && sid > 0L) {
            apiClient.deleteCategoryRule(sid)
        }
        AutoLedgerCategoryMemory.removeRule(appContext, rule.txType, rule.matchKey)
    }

    fun clear() {
        initialized = false
        lastMetadataRefreshTime = 0L
        _snapshot.value = LedgerSnapshot()
    }
}
