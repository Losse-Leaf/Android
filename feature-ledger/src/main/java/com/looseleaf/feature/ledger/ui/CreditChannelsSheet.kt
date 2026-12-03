package com.looseleaf.feature.ledger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.looseleaf.app.model.CreditChannel
import com.looseleaf.app.theme.ArchiveFontFamilies
import com.looseleaf.app.theme.ArchiveLines
import com.looseleaf.app.theme.ArchiveShapes
import com.looseleaf.app.theme.ArchiveTextStyles
import com.looseleaf.app.ui.components.ArchiveConfirmDialog
import com.looseleaf.app.ui.components.ArchiveDialog
import com.looseleaf.app.ui.components.ArchiveEmptyState
import com.looseleaf.app.ui.components.ArchiveField
import com.looseleaf.app.ui.components.ArchiveSheet
import com.looseleaf.app.ui.components.ArchiveSheetActionButton
import com.looseleaf.app.ui.components.ArchiveTextButton
import com.looseleaf.app.ui.components.ArchiveToastManager
import com.looseleaf.app.ui.components.FolioGlyphs
import com.looseleaf.feature.ledger.theme.LedgerTheme
import kotlinx.coroutines.launch

@Composable
internal fun CreditChannelsSheet(
    channels: List<CreditChannel>,
    onDismissRequest: () -> Unit,
    onCreateChannel: suspend (name: String, repaymentDay: Int, code: String?) -> Unit,
    onUpdateChannel: suspend (id: Long, name: String, repaymentDay: Int, code: String?) -> Unit,
    onDeleteChannel: suspend (id: Long) -> Unit
) {
    val colors = LedgerTheme.colors
    val scope = rememberCoroutineScope()

    var showEditor by remember { mutableStateOf(false) }
    var editingChannel by remember { mutableStateOf<CreditChannel?>(null) }
    var deletingChannel by remember { mutableStateOf<CreditChannel?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    ArchiveSheet(
        onDismissRequest = { if (!isBusy) onDismissRequest() },
        title = "信贷渠道管理",
        actionText = "新建渠道",
        isActionEnabled = !isBusy,
        onAction = {
            editingChannel = null
            showEditor = true
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (channels.isEmpty()) {
                ArchiveEmptyState(
                    title = "暂无信贷渠道",
                    subtitle = "点击右上角「新建渠道」，配置花呗、信用卡等固定还款日",
                    actionText = "新建渠道",
                    onActionClick = {
                        editingChannel = null
                        showEditor = true
                    }
                )
            } else {
                channels.forEach { channel ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(ArchiveShapes.md)
                            .background(colors.surface)
                            .border(ArchiveLines.hairline, colors.borderSubtle, ArchiveShapes.md)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = channel.name,
                                    style = ArchiveTextStyles.label,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (channel.isBuiltin) {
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
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = "每月 ${channel.repaymentDay} 日自动计入账单 · ${channel.code}",
                                style = ArchiveTextStyles.meta,
                                color = colors.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        IconButton(
                            onClick = {
                                editingChannel = channel
                                showEditor = true
                            },
                            enabled = !isBusy,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = FolioGlyphs.Pen,
                                contentDescription = "编辑渠道",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }

                        if (!channel.isBuiltin) {
                            IconButton(
                                onClick = { deletingChannel = channel },
                                enabled = !isBusy,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = FolioGlyphs.Close,
                                    contentDescription = "删除渠道",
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

    if (showEditor) {
        val target = editingChannel
        var name by remember(target) { mutableStateOf(target?.name ?: "") }
        var repayDayText by remember(target) { mutableStateOf((target?.repaymentDay ?: 10).toString()) }
        var codeText by remember(target) { mutableStateOf(target?.code ?: "") }
        var errMsg by remember(target) { mutableStateOf<String?>(null) }

        val repayDayVal = repayDayText.toIntOrNull()
        val isValid = name.isNotBlank() && repayDayVal != null && repayDayVal in 1..31

        ArchiveDialog(onDismissRequest = { if (!isBusy) showEditor = false }) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (target == null) "新建信贷渠道" else "编辑信贷渠道",
                    style = ArchiveTextStyles.sheetTitle,
                    color = colors.textPrimary
                )

                ArchiveField(
                    value = name,
                    onValueChange = { name = it; errMsg = null },
                    label = "渠道名称",
                    placeholder = "如 招商银行信用卡",
                    singleLine = true
                )

                ArchiveField(
                    value = repayDayText,
                    onValueChange = {
                        repayDayText = it.filter(Char::isDigit).take(2)
                        errMsg = null
                    },
                    label = "每月还款日 (1–31)",
                    placeholder = "10",
                    isNumeric = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true
                )

                if (target == null || !target.isBuiltin) {
                    ArchiveField(
                        value = codeText,
                        onValueChange = { codeText = it; errMsg = null },
                        label = "渠道代码（选填，留空自动生成）",
                        placeholder = "如 cmb_credit",
                        singleLine = true
                    )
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
                        onClick = { showEditor = false },
                        enabled = !isBusy
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    ArchiveSheetActionButton(
                        text = if (isBusy) "保存中…" else "保存",
                        enabled = isValid && !isBusy,
                        onClick = {
                            val day = repayDayVal ?: return@ArchiveSheetActionButton
                            isBusy = true
                            scope.launch {
                                runCatching {
                                    if (target == null) {
                                        onCreateChannel(name.trim(), day, codeText.trim().ifEmpty { null })
                                    } else {
                                        onUpdateChannel(
                                            target.id,
                                            name.trim(),
                                            day,
                                            if (target.isBuiltin) null else codeText.trim().ifEmpty { null }
                                        )
                                    }
                                }.onSuccess {
                                    ArchiveToastManager.show(if (target == null) "渠道已创建" else "渠道已更新")
                                    showEditor = false
                                }.onFailure { err ->
                                    errMsg = err.message ?: "保存渠道失败"
                                }
                                isBusy = false
                            }
                        }
                    )
                }
            }
        }
    }

    deletingChannel?.let { channel ->
        ArchiveConfirmDialog(
            title = "删除信贷渠道「${channel.name}」？",
            content = "若该渠道下存在未结清分期计划，服务端将阻止删除。",
            confirmText = "确认删除",
            isDestructive = true,
            onDismiss = { if (!isBusy) deletingChannel = null },
            onConfirm = {
                isBusy = true
                scope.launch {
                    runCatching {
                        onDeleteChannel(channel.id)
                    }.onSuccess {
                        ArchiveToastManager.show("已删除渠道")
                        deletingChannel = null
                    }.onFailure { err ->
                        ArchiveToastManager.show("删除失败: ${err.message}", isError = true)
                    }
                    isBusy = false
                }
            }
        )
    }
}
