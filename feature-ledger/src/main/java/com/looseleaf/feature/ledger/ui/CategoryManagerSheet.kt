package com.looseleaf.feature.ledger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.looseleaf.app.model.CategoryOption
import com.looseleaf.app.model.CreateCategoryRequest
import com.looseleaf.app.model.UpdateCategoryRequest
import com.looseleaf.app.theme.ArchiveFontFamilies
import com.looseleaf.app.theme.ArchiveLines
import com.looseleaf.app.theme.ArchiveShapes
import com.looseleaf.app.theme.ArchiveTextStyles
import com.looseleaf.app.ui.components.ArchiveConfirmDialog
import com.looseleaf.app.ui.components.ArchiveDialog
import com.looseleaf.app.ui.components.ArchiveEmptyState
import com.looseleaf.app.ui.components.ArchiveField
import com.looseleaf.app.ui.components.ArchiveSegmentedTabs
import com.looseleaf.app.ui.components.ArchiveSelectableCapsule
import com.looseleaf.app.ui.components.ArchiveSheet
import com.looseleaf.app.ui.components.ArchiveSheetActionButton
import com.looseleaf.app.ui.components.ArchiveTextButton
import com.looseleaf.app.ui.components.ArchiveToastManager
import com.looseleaf.app.ui.components.FolioGlyphs
import com.looseleaf.feature.ledger.service.AutoLedgerCategoryMemory
import com.looseleaf.feature.ledger.service.LearnedCategoryRule
import com.looseleaf.feature.ledger.theme.LedgerTheme
import kotlinx.coroutines.launch

@Composable
internal fun CategoryManagerSheet(
    expenseOptions: List<CategoryOption>,
    incomeOptions: List<CategoryOption>,
    paymentOptions: List<CategoryOption>,
    onDismissRequest: () -> Unit,
    onCreateCategory: suspend (CreateCategoryRequest) -> Unit,
    onUpdateCategory: suspend (id: Long, req: UpdateCategoryRequest) -> Unit,
    onDeleteCategory: suspend (id: Long, migrateTo: String?) -> Unit,
    onDeleteRule: suspend (LearnedCategoryRule) -> Unit
) {
    val colors = LedgerTheme.colors
    val scope = rememberCoroutineScope()
    val rules by AutoLedgerCategoryMemory.rulesFlow.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var isBusy by remember { mutableStateOf(false) }

    var showCategoryEditor by remember { mutableStateOf(false) }
    var editingCategory by remember { mutableStateOf<CategoryOption?>(null) }
    var deletingCategory by remember { mutableStateOf<CategoryOption?>(null) }
    var deletingRule by remember { mutableStateOf<LearnedCategoryRule?>(null) }

    val currentScope = when (selectedTab) {
        0 -> "expense"
        1 -> "income"
        2 -> "payment"
        else -> "rules"
    }
    val currentCategories = when (selectedTab) {
        0 -> expenseOptions
        1 -> incomeOptions
        2 -> paymentOptions
        else -> emptyList()
    }

    ArchiveSheet(
        onDismissRequest = { if (!isBusy) onDismissRequest() },
        title = "分类与记忆规则",
        actionText = if (selectedTab < 3) "新增" else "完成",
        isActionEnabled = !isBusy,
        onAction = {
            if (selectedTab < 3) {
                editingCategory = null
                showCategoryEditor = true
            } else {
                onDismissRequest()
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ArchiveSegmentedTabs(
                tabs = listOf("支出", "收入", "账户", "规则"),
                selectedIndex = selectedTab,
                onTabSelected = { selectedTab = it }
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (selectedTab < 3) {
                    if (currentCategories.isEmpty()) {
                        ArchiveEmptyState(
                            title = "暂无分类项",
                            subtitle = "点击右上角「新增」创建自定义分类",
                            actionText = "新增分类",
                            onActionClick = {
                                editingCategory = null
                                showCategoryEditor = true
                            }
                        )
                    } else {
                        currentCategories.forEach { option ->
                            val canDelete = option.id > 0L && currentCategories.size > 1
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(ArchiveShapes.md)
                                    .background(colors.surface)
                                    .border(ArchiveLines.hairline, colors.borderSubtle, ArchiveShapes.md)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = option.name,
                                            style = ArchiveTextStyles.label,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (option.isBuiltin) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(ArchiveShapes.sm)
                                                    .background(colors.surfaceElevated)
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = "内置",
                                                    fontSize = 10.sp,
                                                    fontFamily = ArchiveFontFamilies.MonoScale,
                                                    color = colors.textMuted
                                                )
                                            }
                                        }
                                    }
                                    val sub = buildString {
                                        append("已关联 ${option.usageCount} 笔记录")
                                        if (option.keywords.isNotBlank()) {
                                            append(" · 关键词: ${option.keywords}")
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = sub,
                                        style = ArchiveTextStyles.meta,
                                        color = colors.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                if (option.id > 0L) {
                                    IconButton(
                                        onClick = {
                                            editingCategory = option
                                            showCategoryEditor = true
                                        },
                                        enabled = !isBusy,
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = FolioGlyphs.Pen,
                                            contentDescription = "编辑分类",
                                            tint = colors.textSecondary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }

                                if (canDelete) {
                                    IconButton(
                                        onClick = { deletingCategory = option },
                                        enabled = !isBusy,
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = FolioGlyphs.Close,
                                            contentDescription = "删除分类",
                                            tint = colors.alertRed,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    if (rules.isEmpty()) {
                        ArchiveEmptyState(
                            title = "暂无商户分类记忆",
                            subtitle = "在通知栏快捷改类或编辑自动记账分类后会自动沉淀",
                            actionText = "关闭",
                            onActionClick = onDismissRequest
                        )
                    } else {
                        rules.forEach { rule ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(ArchiveShapes.md)
                                    .background(colors.surface)
                                    .border(ArchiveLines.hairline, colors.borderSubtle, ArchiveShapes.md)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${rule.displayName} → ${rule.category}",
                                        style = ArchiveTextStyles.label,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "${if (rule.txType == "income") "收入" else "支出"} · 命中 ${rule.hitCount} 次",
                                        style = ArchiveTextStyles.meta,
                                        color = colors.textMuted,
                                        maxLines = 1
                                    )
                                }
                                IconButton(
                                    onClick = { deletingRule = rule },
                                    enabled = !isBusy,
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        imageVector = FolioGlyphs.Close,
                                        contentDescription = "移除规则",
                                        tint = colors.alertRed,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }

    if (showCategoryEditor && selectedTab < 3) {
        val target = editingCategory
        var name by remember(target, currentScope) { mutableStateOf(target?.name ?: "") }
        var keywords by remember(target, currentScope) { mutableStateOf(target?.keywords ?: "") }
        var renameRecords by remember(target) { mutableStateOf(true) }
        var errMsg by remember(target) { mutableStateOf<String?>(null) }

        ArchiveDialog(onDismissRequest = { if (!isBusy) showCategoryEditor = false }) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (target == null) "新增分类" else "编辑分类「${target.name}」",
                    style = ArchiveTextStyles.sheetTitle,
                    color = colors.textPrimary
                )

                ArchiveField(
                    value = name,
                    onValueChange = { name = it; errMsg = null },
                    label = "名称",
                    placeholder = if (currentScope == "payment") "如 招商储蓄卡" else "建议 2-4 字，如 咖啡",
                    singleLine = true
                )

                if (currentScope != "payment") {
                    ArchiveField(
                        value = keywords,
                        onValueChange = { keywords = it; errMsg = null },
                        label = "自动归类关键词（逗号分隔，选填）",
                        placeholder = "如 星巴克,瑞幸,Manner",
                        singleLine = true
                    )
                }

                if (target != null && name.trim().isNotEmpty() && name.trim() != target.name && target.usageCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "同步更新既有 ${target.usageCount} 笔记录",
                            style = ArchiveTextStyles.body,
                            color = colors.textSecondary
                        )
                        Switch(
                            checked = renameRecords,
                            onCheckedChange = { renameRecords = it }
                        )
                    }
                }

                if (!errMsg.isNullOrBlank()) {
                    Text(
                        text = errMsg.orEmpty(),
                        style = ArchiveTextStyles.meta,
                        color = colors.alertRed
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ArchiveTextButton(
                        text = "取消",
                        onClick = { showCategoryEditor = false },
                        enabled = !isBusy
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    ArchiveSheetActionButton(
                        text = if (isBusy) "保存中…" else "保存",
                        enabled = name.isNotBlank() && !isBusy,
                        onClick = {
                            isBusy = true
                            scope.launch {
                                runCatching {
                                    if (target == null) {
                                        onCreateCategory(
                                            CreateCategoryRequest(
                                                scope = currentScope,
                                                name = name.trim(),
                                                keywords = if (currentScope == "payment") "" else keywords.trim()
                                            )
                                        )
                                    } else {
                                        onUpdateCategory(
                                            target.id,
                                            UpdateCategoryRequest(
                                                name = name.trim(),
                                                keywords = if (currentScope == "payment") null else keywords.trim(),
                                                renameRecords = renameRecords
                                            )
                                        )
                                    }
                                }.onSuccess {
                                    ArchiveToastManager.show(if (target == null) "已新增分类" else "分类已更新")
                                    showCategoryEditor = false
                                }.onFailure { err ->
                                    errMsg = err.message ?: "保存分类失败"
                                }
                                isBusy = false
                            }
                        }
                    )
                }
            }
        }
    }

    deletingCategory?.let { target ->
        val candidates = currentCategories.filter { it.name != target.name }
        var migrateTo by remember(target) {
            mutableStateOf(
                candidates.firstOrNull { it.name == "其他" }?.name ?: candidates.firstOrNull()?.name.orEmpty()
            )
        }
        ArchiveDialog(onDismissRequest = { if (!isBusy) deletingCategory = null }) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "删除「${target.name}」？",
                    style = ArchiveTextStyles.sheetTitle,
                    color = colors.textPrimary
                )
                Text(
                    text = if (target.usageCount > 0) {
                        "该项已关联 ${target.usageCount} 笔记录，请选择迁移目标："
                    } else {
                        "确定从字典中移除此项？此操作不可撤销。"
                    },
                    style = ArchiveTextStyles.body,
                    color = colors.textSecondary
                )

                if (target.usageCount > 0 && candidates.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        candidates.forEach { cand ->
                            ArchiveSelectableCapsule(
                                text = cand.name,
                                selected = migrateTo == cand.name,
                                onClick = { migrateTo = cand.name }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ArchiveTextButton(
                        text = "取消",
                        onClick = { deletingCategory = null },
                        enabled = !isBusy
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    ArchiveSheetActionButton(
                        text = if (isBusy) "删除中…" else "确认删除",
                        enabled = !isBusy && (target.usageCount == 0L || migrateTo.isNotBlank()),
                        onClick = {
                            isBusy = true
                            scope.launch {
                                runCatching {
                                    onDeleteCategory(
                                        target.id,
                                        if (target.usageCount > 0) migrateTo else null
                                    )
                                }.onSuccess {
                                    ArchiveToastManager.show("已删除分类")
                                    deletingCategory = null
                                }.onFailure { err ->
                                    ArchiveToastManager.show("删除失败: ${err.message}", isError = true)
                                }
                                isBusy = false
                            }
                        }
                    )
                }
            }
        }
    }

    deletingRule?.let { rule ->
        ArchiveConfirmDialog(
            title = "清除规则「${rule.displayName}」？",
            content = "移除后自动记账将恢复关键词与默认启发式归类。",
            confirmText = "移除",
            isDestructive = true,
            onDismiss = { if (!isBusy) deletingRule = null },
            onConfirm = {
                isBusy = true
                scope.launch {
                    runCatching {
                        onDeleteRule(rule)
                    }.onSuccess {
                        ArchiveToastManager.show("已清除规则")
                        deletingRule = null
                    }.onFailure { err ->
                        ArchiveToastManager.show("清除失败: ${err.message}", isError = true)
                    }
                    isBusy = false
                }
            }
        )
    }
}
