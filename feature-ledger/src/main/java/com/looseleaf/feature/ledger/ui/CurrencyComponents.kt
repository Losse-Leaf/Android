package com.looseleaf.feature.ledger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.looseleaf.app.theme.ArchiveFontFamilies
import com.looseleaf.app.theme.ArchiveLines
import com.looseleaf.app.theme.ArchiveShapes
import com.looseleaf.app.theme.ArchiveTextStyles
import com.looseleaf.app.ui.components.ArchiveDivider
import com.looseleaf.app.ui.components.ArchiveField
import com.looseleaf.app.ui.components.ArchiveSheet
import com.looseleaf.app.ui.components.ArchiveTextButton
import com.looseleaf.app.utils.CurrencyCatalog
import com.looseleaf.app.utils.FormatUtils
import com.looseleaf.feature.ledger.theme.LedgerTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CurrencyPickerSheet(
    selectedCurrency: String,
    exchangeRates: Map<String, Double>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LedgerTheme.colors
    val normSelected = CurrencyCatalog.normalizeCode(selectedCurrency)
    var showAll by remember {
        mutableStateOf(CurrencyCatalog.EXTRA_CURRENCIES.any { it.code == normSelected })
    }
    val list = if (showAll) CurrencyCatalog.ALL_CURRENCIES else CurrencyCatalog.COMMON_CURRENCIES

    ArchiveSheet(
        onDismissRequest = onDismiss,
        title = "选择币种"
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            list.forEachIndexed { idx, info ->
                val isSelected = info.code == normSelected
                val rate = exchangeRates[info.code] ?: CurrencyCatalog.defaultRateToCny(info.code)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ArchiveShapes.md)
                        .background(if (isSelected) colors.accentSoft else colors.background)
                        .border(
                            width = if (isSelected) 1.dp else ArchiveLines.hairline,
                            color = if (isSelected) colors.accent else colors.borderSubtle,
                            shape = ArchiveShapes.md
                        )
                        .clickable(role = Role.RadioButton) {
                            onSelect(info.code)
                            onDismiss()
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .width(44.dp)
                            .clip(ArchiveShapes.sm)
                            .background(if (isSelected) colors.accent.copy(alpha = 0.16f) else colors.surfaceElevated)
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = info.symbol.trim(),
                            fontFamily = ArchiveFontFamilies.MonoScale,
                            fontWeight = FontWeight.SemiBold,
                            style = ArchiveTextStyles.label,
                            color = if (isSelected) colors.archive.accentSmallText else colors.textPrimary
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${info.code} · ${info.name}",
                            style = ArchiveTextStyles.label,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = colors.textPrimary
                        )
                        if (info.code != "CNY") {
                            Text(
                                text = "1 ${info.code} ≈ ${CurrencyCatalog.formatRate(rate)} CNY",
                                style = ArchiveTextStyles.meta,
                                color = colors.textMuted
                            )
                        } else {
                            Text(
                                text = "本位币（默认）",
                                style = ArchiveTextStyles.meta,
                                color = colors.textMuted
                            )
                        }
                    }
                    if (isSelected) {
                        Text(
                            text = "当前",
                            style = ArchiveTextStyles.meta,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.archive.accentSmallText
                        )
                    }
                }
                if (idx != list.lastIndex) {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            ArchiveDivider()
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                ArchiveTextButton(
                    text = if (showAll) "仅显示常用币种" else "显示更多币种 (${CurrencyCatalog.EXTRA_CURRENCIES.size})",
                    onClick = { showAll = !showAll }
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CurrencyRateEditorSheet(
    currencyCode: String,
    originalAmountMinor: Long,
    initialCnyCents: Long,
    initialRate: Double,
    referenceRate: Double,
    onApply: (cnyCents: Long, rate: Double) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LedgerTheme.colors
    var cnyInput by remember(currencyCode, initialCnyCents) {
        mutableStateOf(
            if (initialCnyCents > 0L) FormatUtils.centsToYuanString(initialCnyCents, includeSymbol = false) else ""
        )
    }
    var rateInput by remember(currencyCode, initialRate) {
        mutableStateOf(CurrencyCatalog.formatRate(initialRate))
    }

    val parsedCny = FormatUtils.yuanToCents(cnyInput)
    val parsedRate = rateInput.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    ArchiveSheet(
        onDismissRequest = onDismiss,
        title = "调整折算 ($currencyCode → CNY)",
        actionText = "应用",
        isActionEnabled = (originalAmountMinor <= 0L && (parsedRate ?: 0.0) > 0.0) || parsedCny > 0L,
        onAction = {
            val finalRate = parsedRate ?: if (originalAmountMinor > 0L && parsedCny > 0L) {
                CurrencyCatalog.computeRate(parsedCny, originalAmountMinor)
            } else {
                referenceRate
            }
            val finalCny = if (parsedCny > 0L) {
                parsedCny
            } else {
                CurrencyCatalog.convertToCnyCents(originalAmountMinor, finalRate)
            }
            onApply(finalCny, CurrencyCatalog.roundRate6(finalRate))
            onDismiss()
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (originalAmountMinor > 0L) {
                Text(
                    text = "原币金额：${CurrencyCatalog.formatAmount(originalAmountMinor, currencyCode)}",
                    style = ArchiveTextStyles.label,
                    color = colors.textSecondary
                )
            }

            if (originalAmountMinor > 0L) {
                ArchiveField(
                    value = cnyInput,
                    onValueChange = { raw ->
                        val cleaned = FormatUtils.sanitizeDecimalYuanInput(raw)
                        cnyInput = cleaned
                        val newCny = FormatUtils.yuanToCents(cleaned)
                        if (newCny > 0L) {
                            rateInput = CurrencyCatalog.formatRate(
                                CurrencyCatalog.computeRate(newCny, originalAmountMinor)
                            )
                        }
                    },
                    label = "实扣人民币 (¥)",
                    placeholder = "按实际账单扣款填写，自动反推汇率",
                    isNumeric = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true
                )
            }

            ArchiveField(
                value = rateInput,
                onValueChange = { raw ->
                    val cleaned = sanitizeRateInput(raw)
                    rateInput = cleaned
                    val newRate = cleaned.toDoubleOrNull()
                    if (newRate != null && newRate > 0.0 && originalAmountMinor > 0L) {
                        val newCny = CurrencyCatalog.convertToCnyCents(originalAmountMinor, newRate)
                        cnyInput = FormatUtils.centsToYuanString(newCny, includeSymbol = false)
                    }
                },
                label = "汇率 (1 $currencyCode = ? CNY)",
                isNumeric = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "参考汇率：${CurrencyCatalog.formatRate(referenceRate)}",
                    style = ArchiveTextStyles.meta,
                    color = colors.textMuted
                )
                ArchiveTextButton(
                    text = "恢复参考汇率",
                    onClick = {
                        rateInput = CurrencyCatalog.formatRate(referenceRate)
                        if (originalAmountMinor > 0L) {
                            val newCny = CurrencyCatalog.convertToCnyCents(originalAmountMinor, referenceRate)
                            cnyInput = FormatUtils.centsToYuanString(newCny, includeSymbol = false)
                        }
                    }
                )
            }
        }
    }
}

internal fun sanitizeRateInput(raw: String): String {
    val filtered = raw.filter { it.isDigit() || it == '.' }
    val dotIdx = filtered.indexOf('.')
    if (dotIdx == -1) return filtered.take(6)
    val integerPart = filtered.substring(0, dotIdx).take(6)
    val fractionalPart = filtered.substring(dotIdx + 1).filter { it.isDigit() }.take(6)
    return "$integerPart.$fractionalPart"
}
