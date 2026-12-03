package com.looseleaf.app.ui.stream

import com.looseleaf.app.BuildConfig
import com.looseleaf.app.data.local.AppDatabase

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import android.util.Log
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import android.Manifest
import android.net.Uri
import androidx.fragment.app.FragmentActivity
import com.looseleaf.app.darkroom.ImagePipeline
import com.looseleaf.app.darkroom.ProcessedImageResult
import com.looseleaf.app.data.api.APIClient
import com.looseleaf.app.data.security.BiometricHelper
import com.looseleaf.app.data.security.CredentialStore
import com.looseleaf.app.data.sync.OfflineMediaFileItem
import com.looseleaf.app.data.sync.StreamWindowPage
import com.looseleaf.app.data.sync.SyncManager
import com.looseleaf.app.model.Attachment
import com.looseleaf.app.model.CreateEntryRequest
import com.looseleaf.app.model.CreateWishRequest
import com.looseleaf.app.model.LifeEntry
import com.looseleaf.app.model.Wish
import com.looseleaf.app.theme.ArchiveFontFamilies
import com.looseleaf.app.theme.ArchiveMotion
import com.looseleaf.app.theme.LooseLeafTheme
import com.looseleaf.app.ui.components.*
import com.looseleaf.app.updater.ReleaseInfo
import com.looseleaf.app.updater.UpdateCheckResult
import com.looseleaf.app.updater.UpdateChecker
import com.looseleaf.app.utils.FormatUtils
import com.looseleaf.app.utils.LocationHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.compose.ui.res.stringResource
import com.looseleaf.app.R
import androidx.compose.ui.res.painterResource
/**
 * 进程级一次性标记：避免每次进入时间流都请求 GitHub Releases
 * MOB-P1-43：未认证的 GitHub API 只有 60 次/小时/IP 的限额，
 * 每次冷启动都查一次既浪费流量也容易撞限流。
 * 这里在 SharedPreferences 里记下「上次检查时间」，6 小时内不再重复请求。
 */
private var updateCheckedThisProcess = false
private const val UPDATE_CHECK_PREFS = "looseleaf_update_check"
private const val KEY_LAST_CHECK_AT = "last_check_at"
private val releaseInfoJson = Json { ignoreUnknownKeys = true }
private const val UPDATE_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

private fun shouldCheckForUpdate(context: android.content.Context): Boolean {
    val prefs = context.getSharedPreferences(UPDATE_CHECK_PREFS, android.content.Context.MODE_PRIVATE)
    val last = prefs.getLong(KEY_LAST_CHECK_AT, 0L)
    val now = System.currentTimeMillis()
    return (now - last >= UPDATE_CHECK_INTERVAL_MS)
}

private fun markUpdateChecked(context: android.content.Context) {
    val prefs = context.getSharedPreferences(UPDATE_CHECK_PREFS, android.content.Context.MODE_PRIVATE)
    prefs.edit().putLong(KEY_LAST_CHECK_AT, System.currentTimeMillis()).apply()
}

/** MOB-P1-32：时间流分页窗口大小（首屏 60 条，滚动到底再取下一批） */
private const val STREAM_PAGE_SIZE = 60

/** 热力图单元格步长（dp） */

/**
 * 生活时间流主界面 (StreamScreen)
 * 承载散页随笔与相片记录，支持那年今日回响、多维筛选、全局搜索、详情查阅与行内修订。
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun StreamScreen(
    modifier: Modifier = Modifier,
    /** 搜索结果跳转到心愿单（参数为心愿服务端主键） */
    onOpenWishTarget: ((Long) -> Unit)? = null,
    /** 外部指定初始内容筛选 */
    initialContentFilter: Set<String>? = null,
    onContentFilterConsumed: (() -> Unit)? = null,
    /** 再次点按底栏当前 Tab 触发的平滑回顶计数器 */
    scrollToTopTrigger: Int = 0,
    /** 桌面快捷方式 / 系统分享直达速记抽屉 */
    externalQuickNoteToken: Int = 0,
    externalQuickNoteCamera: Boolean = false,
    externalSharedText: String? = null,
    externalSharedImageUris: List<android.net.Uri> = emptyList(),
    onExternalQuickNoteConsumed: (() -> Unit)? = null,
    /** 顶栏设置入口 */
    onOpenSettings: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = LooseLeafTheme.colors
    val apiClient = remember { APIClient.getInstance(context) }
    val syncManager = remember { SyncManager.getInstance(context) }
    val credentialStore = remember { CredentialStore.getInstance(context) }

    // MOB-P1-86：区分「首轮加载中」/「真的没有记录」/「筛选后无匹配」
    val firstSyncCompleted by syncManager.firstSyncCompletedFlow.collectAsStateWithLifecycle()
    val pendingCount by syncManager.pendingEventCountFlow.collectAsStateWithLifecycle()
    val failedCount by syncManager.failedEventCountFlow.collectAsStateWithLifecycle()
    // MOB-P1-23：徽标是否显示用 derivedStateOf 表达 ——
    // 直接读 StateFlow 会让「计数变化」与「是否显示」耦合在同一次重组里，
    // 派生后只有布尔结果变化才通知下游，无关子树免于重组。
    val hasPending by remember { derivedStateOf { pendingCount > 0 } }
    val hasFailed by remember { derivedStateOf { failedCount > 0 } }

    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    var filterCriteria by rememberSaveable(stateSaver = StreamFilterCriteriaSaver) {
        mutableStateOf(StreamFilterCriteria())
    }
    var showFilterSheet by remember { mutableStateOf(false) }

    // 外部带筛选进来：应用一次后立即回调清空，
    // 否则用户手动清掉筛选、切走再切回时会被重新加回来。
    LaunchedEffect(initialContentFilter) {
        val contents = initialContentFilter ?: return@LaunchedEffect
        filterCriteria = filterCriteria.copy(contents = contents)
        onContentFilterConsumed?.invoke()
        listState.scrollToItem(0)
    }
    var isRefreshing by remember { mutableStateOf(false) }
    // 更新横幅走 JSON 持久化（ReleaseInfo 含非 Saveable 字段）：旋转后不再永久消失
    var cloudUpdateJson by rememberSaveable { mutableStateOf<String?>(null) }
    val cloudUpdate: ReleaseInfo? = remember(cloudUpdateJson) {
        cloudUpdateJson?.let {
            runCatching { releaseInfoJson.decodeFromString<ReleaseInfo>(it) }.getOrNull()
        }
    }
    var showCloudUpdateDialog by remember { mutableStateOf(false) }

    // 那年今日状态
    var remoteOnThisDay by remember { mutableStateOf<List<LifeEntry>>(emptyList()) }
    var isOnThisDayExpanded by rememberSaveable { mutableStateOf(true) }

    // 全局检索与速记随笔状态
    var showSearchDialog by remember { mutableStateOf(false) }
    var showQuickNoteDialog by remember { mutableStateOf(false) }
    var entryToDelete by remember { mutableStateOf<LifeEntry?>(null) }

    // 钢笔尖 FAB 随列表滚动方向动态展开与收缩（向下滚动收缩淡出，向上滚动或停止恢复）
    var isFabExpanded by rememberSaveable { mutableStateOf(true) }

    LaunchedEffect(listState) {
        var lastFirstVisibleItemIndex = 0
        var lastFirstVisibleItemScrollOffset = 0
        snapshotFlow {
            Triple(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, listState.isScrollInProgress)
        }.collect { (index, offset, _) ->
            if (index == 0 && offset < 24) {
                isFabExpanded = true
            } else if (index > lastFirstVisibleItemIndex || (index == lastFirstVisibleItemIndex && offset > lastFirstVisibleItemScrollOffset + 10)) {
                // 向下滚动时收缩并保持隐藏，避免遮挡底部条目日期
                isFabExpanded = false
            } else if (index < lastFirstVisibleItemIndex || (index == lastFirstVisibleItemIndex && offset < lastFirstVisibleItemScrollOffset - 10)) {
                // 向上滚动时恢复显示
                isFabExpanded = true
            }
            lastFirstVisibleItemIndex = index
            lastFirstVisibleItemScrollOffset = offset
        }
    }

    // 生物识别弹窗标题：必须在 composable 作用域取值（onClick lambda 不是 composable）
    val deleteEntryBiometricTitle = stringResource(R.string.stream_screen_title_02)

    // 失败事件处置抽屉（单条重试 / 全部重试）
    var showFailedEventsSheet by remember { mutableStateOf(false) }

    val mastheadDensity = androidx.compose.ui.platform.LocalDensity.current
    var mastheadRangePx by remember { mutableStateOf(with(mastheadDensity) { 56.dp.toPx() }) }
    val mastheadOffsetState = rememberSaveable { mutableFloatStateOf(0f) }
    val mastheadScroll = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: androidx.compose.ui.geometry.Offset, source: NestedScrollSource): androidx.compose.ui.geometry.Offset {
                val dy = available.y
                val range = mastheadRangePx
                if (range <= 0f) return androidx.compose.ui.geometry.Offset.Zero
                val listAtTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
                val shouldHandle = dy < 0f || (dy > 0f && listAtTop)
                if (!shouldHandle) return androidx.compose.ui.geometry.Offset.Zero
                val old = mastheadOffsetState.floatValue
                val next = (old + dy).coerceIn(-range, 0f)
                mastheadOffsetState.floatValue = next
                return androidx.compose.ui.geometry.Offset(0f, next - old)
            }
        }
    }
    val coverCollapseFractionProvider: () -> Float = remember {
        {
            val range = mastheadRangePx
            if (range <= 0f) 0f else (-mastheadOffsetState.floatValue / range).coerceIn(0f, 1f)
        }
    }
    // 松手吸附：滚动一停就把半收起的刊头送到最近的端点；新一轮滚动会取消进行中的吸附
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .collectLatest { scrolling ->
                if (scrolling) return@collectLatest
                val current = mastheadOffsetState.floatValue
                val range = mastheadRangePx
                if (current == 0f || current <= -range) return@collectLatest
                val listAtTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
                val target = if (listAtTop && current > -range / 2f) 0f else -range
                androidx.compose.animation.core.animate(
                    initialValue = current,
                    targetValue = target,
                    animationSpec = ArchiveMotion.glide()
                ) { value, _ -> mastheadOffsetState.floatValue = value }
            }
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            mastheadOffsetState.floatValue = 0f
            listState.animateScrollToItem(0)
        }
    }

    var activeCameraQuickNote by remember { mutableStateOf(false) }
    var activeSharedText by remember { mutableStateOf<String?>(null) }
    var activeSharedUris by remember { mutableStateOf<List<android.net.Uri>>(emptyList()) }
    LaunchedEffect(externalQuickNoteToken) {
        if (externalQuickNoteToken > 0) {
            activeCameraQuickNote = externalQuickNoteCamera
            activeSharedText = externalSharedText
            activeSharedUris = externalSharedImageUris
            showQuickNoteDialog = true
            onExternalQuickNoteConsumed?.invoke()
        }
    }

    // 单条档案详情与编辑弹窗状态
    var detailDialogEntry by remember { mutableStateOf<LifeEntry?>(null) }

    val selectEntry = remember { { entry: LifeEntry -> detailDialogEntry = entry } }
    var lightboxPhoto by remember { mutableStateOf<LightboxPayload?>(null) }

    // 更新检查：整个进程只查一次，失败静默（避免每次切 Tab 都打 GitHub API）
    LaunchedEffect(Unit) {
        if (!updateCheckedThisProcess && cloudUpdate == null && shouldCheckForUpdate(context)) {
            runCatching {
                val result = withContext(Dispatchers.IO) { UpdateChecker.checkForUpdates() }
                when (result) {
                    is UpdateCheckResult.HasUpdate -> {
                        updateCheckedThisProcess = true
                        markUpdateChecked(context)
                        cloudUpdateJson = releaseInfoJson.encodeToString(result.release)
                    }
                    is UpdateCheckResult.AlreadyLatest -> {
                        updateCheckedThisProcess = true
                        markUpdateChecked(context)
                    }
                    else -> Unit
                }
            }.onFailure { error ->
                Log.w("StreamScreen", "更新检查失败，已忽略: ${error.message}")
            }
        }
    }

    // 进入时间流时向云端增量拉取一次（游标推进后流量极低），失败时在首屏展示错误原因与重试入口。
    var streamLoadError by remember { mutableStateOf<String?>(null) }
    var isRetryingStream by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // 会话门禁改为**进程级**标志：原先 rememberSaveable 在系统回收进程后恢复时
        // 仍为 true，新会话里时间流不再首拉，用户对着陈旧数据无提示。
        // 失败同样标记（进程内不反复自动重试，重试交给用户手上的按钮）。
        if (!SyncManager.isSessionPullDone("stream")) {
            isRetryingStream = true
            // pullStreamData 本身返回 Result；再套 runCatching 会把
            // Result.failure 包成「外层成功」，失败被吞掉、首屏永远转圈。
            // 页面切走引发的协程取消绝不能当成失败吞掉，必须向上传播。
            val result = try {
                syncManager.pullStreamData()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            isRetryingStream = false
            result.onSuccess {
                streamLoadError = null
                SyncManager.markSessionPullDone("stream")
            }
            result.onFailure { error ->
                if (error is CancellationException) return@onFailure
                // 401 单独提示：会话失效或已退出
                val message = when {
                    error.message?.contains("401") == true ||
                        error.message?.contains("未授权") == true ||
                        error.message?.contains("缺少有效的访问凭证") == true ->
                        "登录状态已失效，请重新登录"
                    else -> error.message ?: "无法连接服务器"
                }
                streamLoadError = message
                // 同时写 logcat：用户抓一份 logcat 就能定位，不用靠猜
                Log.w("LooseLeaf/Stream", "时间流拉取失败: $message", error)
                ArchiveToastManager.show("时间流拉取失败：$message", isError = true)
            }
        }
    }

    // 那年今日：进入时间流时向服务端对齐一次（同一天内有本地缓存，MOB-P2-35）
    LaunchedEffect(Unit) {
        runCatching { remoteOnThisDay = syncManager.fetchOnThisDayCached() }
    }

    // 合并云端那年今日与本地往年同月同日条目：
    // 本地匹配已在 SyncManager 的 Default 线程管道里完成（AOPT-03c），此处只做选择
    val localOnThisDay by syncManager.localOnThisDayFlow.collectAsStateWithLifecycle()
    val onThisDayEntries = remember(localOnThisDay, remoteOnThisDay) {
        remoteOnThisDay.ifEmpty { localOnThisDay }
    }

    // 年份列表同样来自后台派生流，不在 composition 里遍历全表
    val availableYears by syncManager.availableYearsFlow.collectAsStateWithLifecycle()

    // ============================================================
    // MOB-P1-32 / AND-2：时间流分页窗口 + 增量行模型
    // ============================================================
    // 改造前：把全量档案一次性物化进内存（2 万条 ≈ 20MB 常驻），
    // 再在 Kotlin 侧做分类/年份过滤与行模型装配 —— 每次同步后都要重算一遍。
    // 改造后：
    //   1) 过滤（分类 / 年份 / 月份 / 内容）下沉到 SQL，只取当前窗口；
    //   2) 列表只持有「已加载窗口」的数据，内存与数据量解耦；
    //   3) 行模型由 StreamRowsBuilder 增量维护：翻页只算新行，
    //      key 用稳定业务 id（重复 id 才加出现次序号），顶部插入不会洗掉旧 key。
    val loadedEntries = remember { mutableStateListOf<LifeEntry>() }
    val streamRows = remember { mutableStateListOf<StreamRowItem>() }
    var streamRowsVersion by remember { mutableIntStateOf(0) }
    val rowsBuilder = remember { StreamRowsBuilder() }
    var totalCount by remember { mutableIntStateOf(0) }
    var hasMore by remember { mutableStateOf(true) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var loadMoreFailed by remember { mutableStateOf(false) }
    // 窗口代号：筛选切换 / 同步刷新会让在途的分页结果作废，防止旧页追加到新窗口。
    var windowGeneration by remember { mutableIntStateOf(0) }
    // 刷新窗口期间禁止分页：否则「刷新先取 N 条、分页后补一页」时，
    // 先完成的分页会被后完成的整窗替换吞掉。
    var isRefreshingWindow by remember { mutableStateOf(false) }

    suspend fun loadWindow(offset: Int, limit: Int): StreamWindowPage =
        withContext(Dispatchers.IO) {
            // 组合筛选条件直接下沉到 Room SQL 查询层
            syncManager.loadStreamWindowFiltered(
                categories = filterCriteria.categories,
                year = filterCriteria.year,
                month = filterCriteria.month,
                contents = filterCriteria.contents,
                offset = offset,
                limit = limit
            )
        }

    // 1) 筛选条件变化 → 重置窗口并加载第一页
    LaunchedEffect(filterCriteria) {
        val generation = ++windowGeneration
        isLoadingMore = false
        loadMoreFailed = false
        isRefreshingWindow = true
        loadedEntries.clear()
        streamRows.clear()
        rowsBuilder.clear()
        hasMore = true
        try {
            val firstPage = loadWindow(0, STREAM_PAGE_SIZE)
            if (generation != windowGeneration) return@LaunchedEffect
            loadedEntries.addAll(firstPage.entries)
            streamRows.addAll(rowsBuilder.replace(firstPage.entries))
            streamRowsVersion++
            totalCount = firstPage.totalCount
            hasMore = firstPage.entries.size < firstPage.totalCount
        } finally {
            if (generation == windowGeneration) isRefreshingWindow = false
        }
    }

    // 2) 数据变更（同步完成 / 本地乐观写入）→ 刷新当前窗口（保持滚动位置）
    //
    // AND-3：entriesRevisionFlow 在 SyncManager 里已经做了 debounce + conflate，
    // 一次分页同步最多只在这里触发一次重载（原来每写一页就整窗重载一次）。
    LaunchedEffect(Unit) {
        syncManager.entriesRevisionFlow.collect {
            val generation = ++windowGeneration
            isLoadingMore = false
            loadMoreFailed = false
            isRefreshingWindow = true
            try {
                val windowSize = maxOf(loadedEntries.size, STREAM_PAGE_SIZE)
                val refreshed = loadWindow(0, windowSize)
                if (generation != windowGeneration) return@collect
                val rows = rowsBuilder.replace(refreshed.entries)
                // SnapshotStateList 原地替换：不产生 `loadedEntries + more` 的全量拷贝
                loadedEntries.clear()
                loadedEntries.addAll(refreshed.entries)
                streamRows.clear()
                streamRows.addAll(rows)
                streamRowsVersion++
                totalCount = refreshed.totalCount
                hasMore = refreshed.entries.size < refreshed.totalCount
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e("LooseLeaf/Stream", "Error refreshing window in collect", e)
            } finally {
                if (generation == windowGeneration) isRefreshingWindow = false
            }
        }
    }

    // 3) 滚动接近底部 → 加载下一页（比较可见下标与 LazyColumn 实际总项数，避免 stickyHeader 干扰，且不再跑冗余 COUNT）
    LaunchedEffect(listState) {
        snapshotFlow {
            val layout = listState.layoutInfo
            (layout.visibleItemsInfo.lastOrNull()?.index ?: 0) to layout.totalItemsCount
        }.collect { (lastVisible, totalItems) ->
            if (
                loadedEntries.isNotEmpty() &&
                totalItems > 0 &&
                !isRefreshingWindow &&
                hasMore && !isLoadingMore && !loadMoreFailed && lastVisible >= totalItems - 6
            ) {
                isLoadingMore = true
                val generation = windowGeneration
                try {
                    val more = withContext(Dispatchers.IO) {
                        syncManager.loadStreamPageFiltered(
                            categories = filterCriteria.categories,
                            year = filterCriteria.year,
                            month = filterCriteria.month,
                            contents = filterCriteria.contents,
                            offset = loadedEntries.size,
                            limit = STREAM_PAGE_SIZE
                        )
                    }
                    if (generation != windowGeneration) {
                        return@collect
                    }
                    if (more.isNotEmpty()) {
                        loadedEntries.addAll(more)
                        streamRows.addAll(rowsBuilder.append(more))
                        streamRowsVersion++
                    }
                    hasMore = more.size >= STREAM_PAGE_SIZE && loadedEntries.size < totalCount
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("StreamScreen", "加载更多数据失败: ${e.message}")
                    loadMoreFailed = true
                } finally {
                    isLoadingMore = false
                }
            }
        }
    }

    // 4) 行模型装配已并入上面的增量路径（AND-2），不再有「loadedEntries 变化 → 全量 mapIndexed」。

    // 下拉刷新与顶栏按钮共用的同步动作（AOPT-06）
    val refreshArchive: () -> Unit = {
        if (!isRefreshing) {
            scope.launch {
                isRefreshing = true
                val res = syncManager.pullStreamData()
                runCatching { remoteOnThisDay = apiClient.fetchOnThisDay().entries }
                isRefreshing = false
                if (res.isSuccess) {
                    ArchiveToastManager.show("档案已增量同步")
                } else {
                    ArchiveToastManager.show(res.exceptionOrNull()?.message ?: "同步未完成", isError = true)
                }
            }
        }
    }

    NoiseBackground(modifier = modifier) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .widthIn(max = 680.dp)
                    .align(Alignment.TopCenter)
                    .nestedScroll(mastheadScroll)
            ) {
            // 顶栏：本子封面条 (Collapsible Book Cover Header)
            StreamCoverHeader(
                collapseFractionProvider = coverCollapseFractionProvider,
                activeFilterCount = filterCriteria.activeCount,
                onFilterClick = { showFilterSheet = true },
                onSearchClick = { showSearchDialog = true },
                isSyncing = isRefreshing,
                pendingCount = pendingCount,
                failedCount = failedCount,
                onFailedStampClick = { showFailedEventsSheet = true },
                onPendingStampClick = {
                    scope.launch {
                        ArchiveToastManager.show("发件箱已重新排队，联网后自动上传 ($pendingCount 项待重放)")
                        syncManager.scheduleSync()
                    }
                },
                onOpenSettings = onOpenSettings,
                onCollapsibleHeightChanged = { h ->
                    val range = h.toFloat()
                    if (range > 0f && range != mastheadRangePx) {
                        // 字号或方向变化导致展开区高度改变时，保持当前收起比例
                        val ratio = if (mastheadRangePx > 0f) mastheadOffsetState.floatValue / mastheadRangePx else 0f
                        mastheadRangePx = range
                        mastheadOffsetState.floatValue = (ratio * range).coerceIn(-range, 0f)
                    }
                }
            )

            // 顶栏下沿 1dp 淡线：只在列表滚动、内容上移时出现，平时不显示
            val showTopBarDivider by remember {
                derivedStateOf {
                    listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(if (showTopBarDivider) colors.borderDivider else Color.Transparent)
            )

            // 新版本可用提示卡片
            cloudUpdate?.let { update ->
                val updateController = rememberAppUpdateController(update)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(com.looseleaf.app.theme.ArchiveShapes.lg)
                        .background(colors.archiveCard)
                        .border(1.dp, colors.borderCard, com.looseleaf.app.theme.ArchiveShapes.lg)
                        .clickable { showCloudUpdateDialog = true }
                        .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.stream_screen_text_tpl_03, update.tagName, UpdateChecker.currentVersionName),
                            style = com.looseleaf.app.theme.ArchiveTextStyles.label,
                            color = colors.inkPrimary
                        )
                        if (updateController.isDownloading) {
                            Spacer(modifier = Modifier.height(4.dp))
                            LinearProgressIndicator(
                                progress = { updateController.downloadProgress },
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).height(4.dp).clip(com.looseleaf.app.theme.ArchiveShapes.full),
                                color = colors.accentSmallText,
                                trackColor = colors.accentSmallText.copy(alpha = 0.2f)
                            )
                            Text(
                                text = stringResource(R.string.stream_screen_text_tpl_04, (updateController.downloadProgress * 100).toInt()),
                                fontSize = 11.sp,
                                fontFamily = ArchiveFontFamilies.MonoScale,
                                color = colors.inkMuted
                            )
                        } else if (updateController.downloadedFile != null) {
                            Text(
                                text = stringResource(R.string.stream_screen_text_03),
                                fontSize = 11.sp,
                                color = colors.accentMoss
                            )
                        }
                    }

                    if (updateController.downloadedFile != null) {
                        Button(
                            onClick = updateController.installDownloaded,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                            shape = com.looseleaf.app.theme.ArchiveShapes.full,
                            elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accentWarm, contentColor = colors.onAccent)
                        ) {
                            Text(stringResource(R.string.stream_screen_install_now), style = com.looseleaf.app.theme.ArchiveTextStyles.label)
                        }
                    } else if (updateController.isDownloading) {
                        Text(
                            text = stringResource(R.string.stream_screen_text_tpl_05, (updateController.downloadProgress * 100).toInt()),
                            fontSize = 12.sp,
                            fontFamily = ArchiveFontFamilies.MonoScale,
                            color = colors.accentSmallText,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    } else {
                        Button(
                            onClick = updateController.startDownloadAndInstall,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                            shape = com.looseleaf.app.theme.ArchiveShapes.full,
                            elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accentWarm, contentColor = colors.onAccent)
                        ) {
                            Text(stringResource(R.string.stream_screen_in_app_update), style = com.looseleaf.app.theme.ArchiveTextStyles.label)
                        }
                    }
                }
            }

            if (showCloudUpdateDialog && cloudUpdate != null) {
                AppUpdateDialogHost(
                    release = cloudUpdate,
                    onDismiss = { showCloudUpdateDialog = false }
                )
            }

            // MOB-P1-24：列表项回调提升为**稳定引用**（放在 items{} 之外），
    // 这样 StreamEntryCard 的参数保持稳定，任意一项状态变化都不会牵连整屏重组。
    val onEntryClick = remember { { entry: LifeEntry -> detailDialogEntry = entry } }
    val onEntryDelete = remember { { entry: LifeEntry -> entryToDelete = entry } }
    val onPhotoClick = remember { { payload: LightboxPayload -> lightboxPhoto = payload } }

    // 切换筛选后滚回顶部
    LaunchedEffect(filterCriteria) {
        listState.scrollToItem(0)
        mastheadOffsetState.floatValue = 0f
    }

            // 时间流列表：封面区下方直接接列表，间距 16dp 由 LazyColumn contentPadding.top 提供
            val isFiltering = filterCriteria.isActive
            val isEmpty = (loadedEntries.isEmpty() && (!isFiltering && onThisDayEntries.isEmpty())) ||
                    (loadedEntries.isEmpty() && isFiltering)
            if (isEmpty) {
                val loadError = streamLoadError
                if (loadError != null) {
                    StreamErrorCard(
                        errorMessage = loadError,
                        isRetrying = isRetryingStream,
                        onRetry = {
                            if (!isRetryingStream) {
                                scope.launch {
                                    isRetryingStream = true
                                    val result = try {
                                        syncManager.pullStreamData()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Result.failure(e)
                                    }
                                    isRetryingStream = false
                                    result.onSuccess {
                                        streamLoadError = null
                                        SyncManager.markSessionPullDone("stream")
                                    }
                                    result.onFailure { error ->
                                        if (error is CancellationException) return@onFailure
                                        streamLoadError = error.message ?: "无法连接中枢"
                                    }
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                    )
                } else if (!firstSyncCompleted) {
                    StreamLoadingSkeleton(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                    )
                } else {
                    StreamEmptyState(
                        isFiltering = isFiltering,
                        onWriteClick = { showQuickNoteDialog = true },
                        onResetFilter = {
                            filterCriteria = StreamFilterCriteria()
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                    )
                }
            } else {
                // 原生下拉刷新手势（AOPT-06）：使用黄铜回形针/书签旋转指示器替代圆形转圈
                val pullToRefreshState = rememberPullToRefreshState()
                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = refreshArchive,
                    state = pullToRefreshState,
                    indicator = {
                        PaperclipPullIndicator(
                            state = pullToRefreshState,
                            isRefreshing = isRefreshing
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        // 预分组：按天聚合生成粘性页签 (Sticky Header)
                        val groupedDays = remember(streamRowsVersion) {
                            val list = mutableListOf<Pair<StreamRowItem, List<StreamRowItem>>>()
                            if (streamRows.isEmpty()) return@remember list
                            var currentHeader = streamRows.first()
                            var currentRows = mutableListOf<StreamRowItem>()
                            for (row in streamRows) {
                                if (row.isFirstOfDay && currentRows.isNotEmpty()) {
                                    list.add(currentHeader to currentRows)
                                    currentHeader = row
                                    currentRows = mutableListOf(row)
                                } else {
                                    currentRows.add(row)
                                }
                            }
                            if (currentRows.isNotEmpty()) {
                                list.add(currentHeader to currentRows)
                            }
                            list
                        }

                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .padding(horizontal = 16.dp),
                            // 刊头下方直接接列表；底部留白让出朱砂印 FAB，防遮挡
                            contentPadding = PaddingValues(top = 6.dp, bottom = 112.dp)
                        ) {
                            // 生效状态提示：有任意筛选生效时，列表顶部显示一行摘要
                            // 如 "日常 · 2026 年 10 月 · 有图"，右侧文字按钮"清除"；点击摘要重新打开面板
                            if (filterCriteria.isActive) {
                                item(key = "stream_active_filter_summary") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 4.dp, bottom = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .weight(1f, fill = false)
                                                .clip(com.looseleaf.app.theme.ArchiveShapes.full)
                                                .background(colors.archiveSubtle)
                                                .clickable { showFilterSheet = true }
                                                .padding(start = 12.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = FolioGlyphs.Filter,
                                                contentDescription = null,
                                                tint = colors.accentSmallText,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = filterCriteria.buildSummaryText(),
                                                style = com.looseleaf.app.theme.ArchiveTextStyles.meta,
                                                fontWeight = FontWeight.Medium,
                                                color = colors.inkPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        Spacer(modifier = Modifier.width(8.dp))

                                        Row(
                                            modifier = Modifier
                                                .clip(com.looseleaf.app.theme.ArchiveShapes.full)
                                                .clickable { filterCriteria = StreamFilterCriteria() }
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = FolioGlyphs.Close,
                                                contentDescription = null,
                                                tint = colors.inkMuted,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = "清除",
                                                style = com.looseleaf.app.theme.ArchiveTextStyles.meta,
                                                color = colors.inkMuted
                                            )
                                        }
                                    }
                                }
                            }

                            // 那年今日 · 岁月回响 折叠卡片（仅在未启用筛选时呈现）
                            if (!filterCriteria.isActive && onThisDayEntries.isNotEmpty()) {
                                item(key = "on_this_day_banner") {
                                    OnThisDayCard(
                                        entries = onThisDayEntries,
                                        isExpanded = isOnThisDayExpanded,
                                        onToggleExpand = {
                                            isOnThisDayExpanded = !isOnThisDayExpanded
                                        },
                                        onSelectEntry = { entry ->
                                            selectEntry(entry)
                                        },
                                        modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)
                                    )
                                }
                            }

                            for ((dayIndex, group) in groupedDays.withIndex()) {
                                val (headerRow, rowsInDay) = group

                                // 岁月留白间隔提示（"历经 N 天…"）：
                                // 放在两组日期之间（上一组最后一条之后、下一组日期头之前），只在间隔 >= 7 天时出现
                                // 联动细节：筛选生效时隐藏间隔提示
                                if (!filterCriteria.isActive && dayIndex > 0 && headerRow.gapDays >= 7) {
                                    item(key = "temporal_gap_${headerRow.year}_${headerRow.monthValue}_${headerRow.dayOfMonth}") {
                                        TemporalGapSeparator(days = headerRow.gapDays)
                                    }
                                }

                        // 月份细线分隔：仅在跨月或首月出现，同月内绝不重复
                        val isMonthChanged = dayIndex == 0 ||
                            groupedDays[dayIndex - 1].first.monthValue != headerRow.monthValue ||
                            groupedDays[dayIndex - 1].first.year != headerRow.year
                        if (isMonthChanged) {
                            item(key = "month_divider_${headerRow.year}_${headerRow.monthValue}") {
                                StreamMonthHeader(
                                    monthDisplay = "${headerRow.year} 年 ${headerRow.monthValue} 月",
                                    isFirst = dayIndex == 0
                                )
                            }
                        }

                        stickyHeader(key = "day_header_${headerRow.year}_${headerRow.monthValue}_${headerRow.dayOfMonth}") {
                            StreamDayHeader(
                                dayOfMonth = headerRow.dayOfMonth,
                                monthValue = headerRow.monthValue,
                                weekday = headerRow.weekdayName,
                                relativeDay = headerRow.relativeDay
                            )
                        }

                        items(
                            items = rowsInDay,
                            key = { row -> row.localKey },
                            contentType = { row ->
                                if (row.entry.attachments.isEmpty()) "text_entry" else "media_entry"
                            }
                        ) { row ->
                            // 散页手账记录条目（直接平铺纸面，内部带 16dp 间距与 1dp 分割线）
                            StreamEntryCard(
                                row = row,
                                apiClient = apiClient,
                                onClick = onEntryClick,
                                onDelete = onEntryDelete,
                                onPhotoClick = onPhotoClick,
                                // 新增 / 撤销删除 / 翻页追加时淡入并平滑让位，而不是整列跳变
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .animateItem(
                                        fadeInSpec = tween(ArchiveMotion.DurationBase),
                                        fadeOutSpec = tween(ArchiveMotion.DurationFast)
                                    )
                            )
                        }
                    }

                    if (isLoadingMore) {
                        item(key = "stream_loading_more_indicator") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(24.dp),
                                    strokeWidth = 2.dp,
                                    color = colors.accentWarm,
                                    trackColor = colors.borderSubtle
                                )
                            }
                        }
                    } else if (loadMoreFailed) {
                        item(key = "stream_load_more_failed_retry") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    modifier = Modifier
                                        .clip(com.looseleaf.app.theme.ArchiveShapes.full)
                                        .background(colors.archiveSubtle)
                                        .clickable {
                                            loadMoreFailed = false
                                            scope.launch {
                                                isLoadingMore = true
                                                val generation = windowGeneration
                                                try {
                                                    val more = withContext(Dispatchers.IO) {
                                                        syncManager.loadStreamPageFiltered(
                                                            categories = filterCriteria.categories,
                                                            year = filterCriteria.year,
                                                            month = filterCriteria.month,
                                                            contents = filterCriteria.contents,
                                                            offset = loadedEntries.size,
                                                            limit = STREAM_PAGE_SIZE
                                                        )
                                                    }
                                                    if (generation != windowGeneration) return@launch
                                                    if (more.isNotEmpty()) {
                                                        loadedEntries.addAll(more)
                                                        streamRows.addAll(rowsBuilder.append(more))
                                                        streamRowsVersion++
                                                    }
                                                    hasMore = more.size >= STREAM_PAGE_SIZE && loadedEntries.size < totalCount
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    Log.w("StreamScreen", "重试加载更多数据失败: ${e.message}")
                                                    loadMoreFailed = true
                                                } finally {
                                                    isLoadingMore = false
                                                }
                                            }
                                        }
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = FolioGlyphs.Sync,
                                        contentDescription = "重试",
                                        tint = colors.inkSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "加载失败，点击重试",
                                        style = com.looseleaf.app.theme.ArchiveTextStyles.meta,
                                        color = colors.inkSecondary
                                    )
                                }
                            }
                        }
                    }
                }
                }
                }
            }
        }

        // 「写一页」悬浮操作按钮：空状态已有主按钮时自动隐藏，避免同屏双入口
        val isStreamCurrentlyEmpty = (loadedEntries.isEmpty() && (!filterCriteria.isActive && onThisDayEntries.isEmpty())) ||
            (loadedEntries.isEmpty() && filterCriteria.isActive)
        ArchiveFab(
            visible = isFabExpanded && !isStreamCurrentlyEmpty,
            onClick = { showQuickNoteDialog = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 22.dp, bottom = 18.dp),
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_fountain_pen),
                    contentDescription = "写一页",
                    tint = colors.onAccent,
                    modifier = Modifier.size(23.dp)
                )
            }
        )

        // 单条记录详情与编辑 Sheet/Dialog
        detailDialogEntry?.let { activeEntry ->
            EntryDetailSheetDialog(
                entry = activeEntry,
                apiClient = apiClient,
                onDismiss = {
                    detailDialogEntry = null
                },
                onSaveEdit = { req, selectedAttachments ->
                    scope.launch {
                        val written = syncManager.updateEntryOptimistic(activeEntry.id, req, selectedAttachments)
                        if (!written) {
                            // 目标行已被并发删除（如编辑期间另一端的删除被同步下来），
                            // 不能假报「已保存」让用户内容凭空消失。
                            ArchiveToastManager.show("该记录已不存在，修订未保存", isError = true)
                            detailDialogEntry = null
                            return@launch
                        }
                        ArchiveToastManager.show("已修订归册")
                        detailDialogEntry = null
                    }
                },
                onDelete = {
                    entryToDelete = activeEntry
                },
                onPhotoClick = { payload ->
                    lightboxPhoto = payload
                }
            )
        }

        // 失败事件处置：展开手账抽屉，支持单条重试、单条放弃与全部重新投递
        if (showFailedEventsSheet) {
            FailedEventsSheet(
                syncManager = syncManager,
                onDismiss = { showFailedEventsSheet = false }
            )
        }

        // 筛选面板（底部弹层，纸色，无投影）
        if (showFilterSheet) {
            StreamFilterSheet(
                criteria = filterCriteria,
                availableYears = availableYears,
                syncManager = syncManager,
                onApply = { newCriteria ->
                    filterCriteria = newCriteria
                },
                onDismiss = { showFilterSheet = false }
            )
        }

        // 撕除确认弹窗
        entryToDelete?.let { entry ->
            ArchiveConfirmDialog(
                title = stringResource(R.string.stream_screen_title_01),
                content = run {
                    val name = if (entry.hasDistinctTitle()) entry.title
                    else entry.content.trim().lineSequence().firstOrNull().orEmpty().let { if (it.length > 16) it.take(16) + "…" else it }
                    if (name.isBlank()) "确认从生活时间流中彻底移除这一页散页？" else "确认从生活时间流中彻底移除《$name》？"
                },
                confirmText = stringResource(R.string.stream_screen_confirmText_01),
                isDestructive = true,
                onConfirm = {
                    // docs/mobile.md §3.4：删除重要日记需要生物识别二次确认
                    val performDelete: () -> Unit = {
                        scope.launch {
                            // MOB-P2-47：删除后给一个「撤销」机会
                            val ticket = syncManager.deleteEntry(entry.id)
                            entryToDelete = null
                            if (detailDialogEntry?.id == entry.id) {
                                detailDialogEntry = null
                            }
                            if (ticket != null) {
                                ArchiveToastManager.showWithAction("已撕除记录", "撤销") {
                                    scope.launch {
                                        val restored = syncManager.undoDeleteEntry(ticket)
                                        ArchiveToastManager.show(
                                            if (restored) "已恢复该条记录" else "已同步到服务端，无法撤销",
                                            isError = !restored
                                        )
                                    }
                                }
                            } else {
                                ArchiveToastManager.show("已撕除记录")
                            }
                        }
                    }
                    val activity = context as? FragmentActivity
                    if (credentialStore.isBiometricsEnabled && activity != null &&
                        BiometricHelper.canAuthenticate(activity)
                    ) {
                        BiometricHelper.authenticate(
                            activity = activity,
                            title = deleteEntryBiometricTitle,
                            subtitle = "删除私人档案需要二次身份确认",
                            onSuccess = { performDelete() },
                            onError = { msg ->
                                ArchiveToastManager.show(msg, isError = true)
                                entryToDelete = null
                            }
                        )
                    } else {
                        performDelete()
                    }
                },
                onDismiss = { entryToDelete = null }
            )
        }

        // 全屏照片灯箱（多图 HorizontalPager）
        lightboxPhoto?.let { payload ->
            ArchiveLightboxViewer(
                imageUrls = payload.urls,
                initialIndex = payload.initialIndex,
                metadataTexts = payload.metas,
                onDismiss = { lightboxPhoto = null }
            )
        }

        // 全局检索对话框
        if (showSearchDialog) {
            GlobalSearchDialog(
                apiClient = apiClient,
                onDismiss = { showSearchDialog = false },
                onSelectEntry = { selectEntry(it) },
                onOpenWish = onOpenWishTarget?.let { open ->
                    { wishId ->
                        // 先关搜索框再跳转，避免抽屉遮挡目标页面
                        showSearchDialog = false
                        open(wishId)
                    }
                }
            )
        }

        // 随手写散页与图文装裱底抽信笺
        if (showQuickNoteDialog) {
            QuickNoteSheet(
                onDismiss = {
                    showQuickNoteDialog = false
                    activeCameraQuickNote = false
                    activeSharedText = null
                    activeSharedUris = emptyList()
                },
                syncManager = syncManager,
                apiClient = apiClient,
                onSuccess = {
                    showQuickNoteDialog = false
                    activeCameraQuickNote = false
                    activeSharedText = null
                    activeSharedUris = emptyList()
                },
                autoLaunchCamera = activeCameraQuickNote,
                initialSharedText = activeSharedText,
                initialSharedImageUris = activeSharedUris
            )
        }
    }
}
}
