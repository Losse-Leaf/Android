package com.looseleaf.feature.ledger

import com.looseleaf.feature.ledger.service.AutoLedgerParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AutoLedgerCurrencyParserTest {

    private val mockRates = mapOf(
        "CNY" to 1.0,
        "USD" to 7.25,
        "HKD" to 0.93,
        "JPY" to 0.048,
        "EUR" to 7.85
    )

    @Test
    fun `parses pure foreign currency bank SMS using cached exchange rates`() {
        val usdBill = AutoLedgerParser.parse(
            content = "【招商银行】您尾号4321信用卡03月15日消费USD 19.99，可用额度USD 5000.00",
            pkg = "com.android.mms",
            exchangeRates = mockRates
        )
        assertNotNull(usdBill)
        assertEquals("expense", usdBill!!.request.type)
        assertEquals("USD", usdBill.request.currency)
        assertEquals(1999L, usdBill.request.originalAmount)
        assertEquals(7.25, usdBill.request.exchangeRate!!, 1e-6)
        assertEquals(14493L, usdBill.request.amount) // round(1999 * 7.25)

        val hkdBill = AutoLedgerParser.parse(
            content = "【中国银行】您的长城卡消费HKD 88.50",
            pkg = "com.android.mms",
            exchangeRates = mockRates
        )
        assertNotNull(hkdBill)
        assertEquals("HKD", hkdBill!!.request.currency)
        assertEquals(8850L, hkdBill.request.originalAmount)
        assertEquals(8231L, hkdBill.request.amount)

        val jpyBill = AutoLedgerParser.parse(
            content = "【工商银行】您的尾号8888信用卡消费JPY 1500",
            pkg = "com.android.mms",
            exchangeRates = mockRates
        )
        assertNotNull(jpyBill)
        assertEquals("JPY", jpyBill!!.request.currency)
        assertEquals(150000L, jpyBill.request.originalAmount)
        assertEquals(7200L, jpyBill.request.amount)

        val cnyWordUsdBill = AutoLedgerParser.parse(
            content = "微信支付 付款给OpenAI $20.00",
            pkg = "com.tencent.mm",
            exchangeRates = mockRates
        )
        assertNotNull(cnyWordUsdBill)
        assertEquals("USD", cnyWordUsdBill!!.request.currency)
        assertEquals(2000L, cnyWordUsdBill.request.originalAmount)
        assertEquals(14500L, cnyWordUsdBill.request.amount)
    }

    @Test
    fun `parses dual currency receipt with exact charged CNY and implied rate`() {
        val wechatDual = AutoLedgerParser.parse(
            content = "微信支付 付款成功 145.20元（USD 20.00）",
            pkg = "com.tencent.mm",
            exchangeRates = mockRates
        )
        assertNotNull(wechatDual)
        assertEquals("USD", wechatDual!!.request.currency)
        assertEquals(2000L, wechatDual.request.originalAmount)
        assertEquals(14520L, wechatDual.request.amount)
        assertEquals(7.26, wechatDual.request.exchangeRate!!, 1e-6)

        val cmbDual = AutoLedgerParser.parse(
            content = "【招商银行】您尾号4321信用卡消费USD 20.00，折合人民币146.20元",
            pkg = "com.android.mms",
            exchangeRates = mockRates
        )
        assertNotNull(cmbDual)
        assertEquals("USD", cmbDual!!.request.currency)
        assertEquals(2000L, cmbDual.request.originalAmount)
        assertEquals(14620L, cmbDual.request.amount)
        assertEquals(7.31, cmbDual.request.exchangeRate!!, 1e-6)
    }

    @Test
    fun `bare yen symbol remains CNY and non-payment rate alerts are ignored`() {
        val cnyBill = AutoLedgerParser.parse(
            content = "微信支付 向瑞幸咖啡付款 ¥18.00",
            pkg = "com.tencent.mm",
            exchangeRates = mockRates
        )
        assertNotNull(cnyBill)
        assertEquals("CNY", cnyBill!!.request.currency)
        assertEquals(1800L, cnyBill.request.amount)
        assertEquals(1800L, cnyBill.request.originalAmount)
        assertEquals(1.0, cnyBill.request.exchangeRate!!, 1e-6)

        val quoteOnly = AutoLedgerParser.parse(
            content = "中国银行 今日美元牌价 USD 7.25",
            pkg = "com.android.mms",
            exchangeRates = mockRates
        )
        assertNull(quoteOnly)
    }
}
