package com.looseleaf.app.utils

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

data class CurrencyInfo(
    val code: String,
    val name: String,
    val symbol: String,
    val decimals: Int = 2
)

/**
 * 全局币种目录与汇率折算工具（全端本位币统一为 CNY，外币保留原币金额与锁定汇率）。
 */
object CurrencyCatalog {

    val COMMON_CURRENCIES: List<CurrencyInfo> = listOf(
        CurrencyInfo(code = "CNY", name = "人民币", symbol = "¥", decimals = 2),
        CurrencyInfo(code = "USD", name = "美元", symbol = "$", decimals = 2),
        CurrencyInfo(code = "HKD", name = "港币", symbol = "HK$", decimals = 2),
        CurrencyInfo(code = "JPY", name = "日元", symbol = "JP¥", decimals = 0),
        CurrencyInfo(code = "EUR", name = "欧元", symbol = "€", decimals = 2),
        CurrencyInfo(code = "GBP", name = "英镑", symbol = "£", decimals = 2),
        CurrencyInfo(code = "SGD", name = "新元", symbol = "S$", decimals = 2),
        CurrencyInfo(code = "AUD", name = "澳元", symbol = "A$", decimals = 2),
        CurrencyInfo(code = "TWD", name = "新台币", symbol = "NT$", decimals = 2),
        CurrencyInfo(code = "KRW", name = "韩元", symbol = "₩", decimals = 0)
    )

    val EXTRA_CURRENCIES: List<CurrencyInfo> = listOf(
        CurrencyInfo(code = "CAD", name = "加元", symbol = "C$", decimals = 2),
        CurrencyInfo(code = "MOP", name = "澳门元", symbol = "MOP$", decimals = 2),
        CurrencyInfo(code = "THB", name = "泰铢", symbol = "฿", decimals = 2),
        CurrencyInfo(code = "MYR", name = "林吉特", symbol = "RM", decimals = 2),
        CurrencyInfo(code = "CHF", name = "瑞郎", symbol = "CHF ", decimals = 2),
        CurrencyInfo(code = "NZD", name = "纽元", symbol = "NZ$", decimals = 2)
    )

    val ALL_CURRENCIES: List<CurrencyInfo> = COMMON_CURRENCIES + EXTRA_CURRENCIES

    private val BY_CODE: Map<String, CurrencyInfo> = ALL_CURRENCIES.associateBy { it.code }

    val DEFAULT_RATES_TO_CNY: Map<String, Double> = mapOf(
        "CNY" to 1.0,
        "USD" to 7.25,
        "HKD" to 0.93,
        "JPY" to 0.048,
        "EUR" to 7.85,
        "GBP" to 9.20,
        "SGD" to 5.40,
        "AUD" to 4.75,
        "TWD" to 0.225,
        "KRW" to 0.0052,
        "CAD" to 5.15,
        "MOP" to 0.90,
        "THB" to 0.21,
        "MYR" to 1.63,
        "CHF" to 8.20,
        "NZD" to 4.30
    )

    fun normalizeCode(raw: String?): String {
        val code = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return code.ifEmpty { "CNY" }
    }

    fun isForeign(raw: String?): Boolean = normalizeCode(raw) != "CNY"

    fun infoOf(raw: String?): CurrencyInfo {
        val code = normalizeCode(raw)
        return BY_CODE[code] ?: CurrencyInfo(code = code, name = code, symbol = "$code ", decimals = 2)
    }

    fun defaultRateToCny(code: String?): Double {
        val norm = normalizeCode(code)
        return DEFAULT_RATES_TO_CNY[norm] ?: 1.0
    }

    fun roundRate6(rate: Double): Double {
        if (!rate.isFinite() || rate <= 0.0) return 1.0
        return (rate * 1_000_000.0).roundToLong() / 1_000_000.0
    }

    /**
     * 按原币种最小整数单位 (*100) 与对人民币汇率，折算为人民币分。
     */
    fun convertToCnyCents(originalAmountMinor: Long, rateToCny: Double): Long {
        if (originalAmountMinor <= 0L) return 0L
        val effectiveRate = if (rateToCny.isFinite() && rateToCny > 0.0) rateToCny else 1.0
        return (originalAmountMinor * effectiveRate).roundToLong().coerceAtLeast(1L)
    }

    /**
     * 由实扣人民币分与原币金额 (*100) 反推汇率 (1 Currency = Rate CNY)，保留 6 位小数。
     */
    fun computeRate(cnyCents: Long, originalAmountMinor: Long): Double {
        if (cnyCents <= 0L || originalAmountMinor <= 0L) return 1.0
        return roundRate6(cnyCents.toDouble() / originalAmountMinor.toDouble())
    }

    /**
     * 格式化任意币种金额。
     * 所有币种均采用 *100 整型存储；对于 JPY/KRW 等零小数币种，整数时不强行显示 `.00`。
     */
    fun formatAmount(amountMinor: Long, currencyCode: String?, includeSymbol: Boolean = true): String {
        val info = infoOf(currencyCode)
        val absMinor = abs(amountMinor)
        val major = absMinor / 100L
        val remainder = absMinor % 100L
        val sign = if (amountMinor < 0L) "-" else ""
        val formattedMajor = String.format(Locale.US, "%,d", major)
        val numStr = if (info.decimals == 0 && remainder == 0L) {
            formattedMajor
        } else {
            "$formattedMajor.${remainder.toString().padStart(2, '0')}"
        }
        return if (includeSymbol) "${sign}${info.symbol}$numStr" else "$sign$numStr"
    }

    fun formatEditableAmount(amountMinor: Long, currencyCode: String?): String {
        val info = infoOf(currencyCode)
        val absMinor = abs(amountMinor)
        val major = absMinor / 100L
        val remainder = absMinor % 100L
        return if (info.decimals == 0 && remainder == 0L) {
            major.toString()
        } else {
            "$major.${remainder.toString().padStart(2, '0')}"
        }
    }

    fun formatRate(rate: Double): String {
        if (!rate.isFinite() || rate <= 0.0) return "1"
        val raw = String.format(Locale.US, "%.6f", roundRate6(rate))
        val trimmed = raw.trimEnd('0').trimEnd('.')
        return trimmed.ifEmpty { "1" }
    }
}
