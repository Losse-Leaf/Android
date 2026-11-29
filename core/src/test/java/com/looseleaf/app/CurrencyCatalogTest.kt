package com.looseleaf.app

import com.looseleaf.app.utils.CurrencyCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrencyCatalogTest {

    @Test
    fun `normalizeCode and isForeign handle blanks and casing`() {
        assertEquals("CNY", CurrencyCatalog.normalizeCode(null))
        assertEquals("CNY", CurrencyCatalog.normalizeCode(" "))
        assertEquals("USD", CurrencyCatalog.normalizeCode(" usd "))
        assertFalse(CurrencyCatalog.isForeign(null))
        assertFalse(CurrencyCatalog.isForeign("cny"))
        assertTrue(CurrencyCatalog.isForeign("USD"))
        assertTrue(CurrencyCatalog.isForeign("jpy"))
    }

    @Test
    fun `convertToCnyCents and computeRate convert deterministically`() {
        assertEquals(14500L, CurrencyCatalog.convertToCnyCents(2000L, 7.25))
        assertEquals(7200L, CurrencyCatalog.convertToCnyCents(150000L, 0.048))
        assertEquals(0L, CurrencyCatalog.convertToCnyCents(0L, 7.25))
        assertEquals(7.30, CurrencyCatalog.computeRate(14600L, 2000L), 1e-6)
        assertEquals(1.0, CurrencyCatalog.computeRate(0L, 2000L), 1e-6)
    }

    @Test
    fun `formatAmount omits decimals for exact zero-decimal currencies`() {
        assertEquals("¥1,234.50", CurrencyCatalog.formatAmount(123450L, "CNY"))
        assertEquals("$20.00", CurrencyCatalog.formatAmount(2000L, "USD"))
        assertEquals("HK$88.50", CurrencyCatalog.formatAmount(8850L, "HKD"))
        assertEquals("JP¥1,500", CurrencyCatalog.formatAmount(150000L, "JPY"))
        assertEquals("₩50,000", CurrencyCatalog.formatAmount(5000000L, "KRW"))
        assertEquals("1500", CurrencyCatalog.formatEditableAmount(150000L, "JPY"))
        assertEquals("20.00", CurrencyCatalog.formatEditableAmount(2000L, "USD"))
    }

    @Test
    fun `formatRate trims trailing zeroes cleanly`() {
        assertEquals("7.25", CurrencyCatalog.formatRate(7.25))
        assertEquals("0.048", CurrencyCatalog.formatRate(0.048))
        assertEquals("0.0052", CurrencyCatalog.formatRate(0.0052))
    }
}
