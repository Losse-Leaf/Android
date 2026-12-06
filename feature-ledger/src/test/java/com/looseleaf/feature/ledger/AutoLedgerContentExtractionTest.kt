package com.looseleaf.feature.ledger

import android.app.Notification
import android.os.Bundle
import com.looseleaf.app.utils.TransactionCategorizer
import com.looseleaf.feature.ledger.data.CachedTransactionEntity
import com.looseleaf.feature.ledger.service.AutoLedgerCategoryMemory
import com.looseleaf.feature.ledger.service.AutoLedgerContentExtractor
import com.looseleaf.feature.ledger.service.AutoLedgerParser
import com.looseleaf.feature.ledger.service.AutoLedgerScreenParser
import com.looseleaf.feature.ledger.service.LedgerNotificationListenerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutoLedgerContentExtractionTest {

    private val expenseDict = listOf("餐饮", "交通", "购物", "居家", "订阅", "娱乐", "医疗", "学习", "其他")
    private val incomeDict = listOf("工资", "副业", "理财", "退款", "其他")

    @Test
    fun `bare folded wechat notification avoids raw prefix copying`() {
        val req = LedgerNotificationListenerService.parseBillFromText(
            content = "微信支付 [3条]微信支付: 已支付¥2.80",
            pkg = "com.tencent.mm",
            expenseCategories = expenseDict
        )
        assertNotNull(req)
        assertEquals(280L, req!!.amount)
        assertEquals("微信支付消费", req.title)
        assertEquals("自动记账：微信支付", req.note)
        assertFalse(req.note!!.contains("[3条]"))
        assertFalse(req.note!!.contains("已支付"))
    }

    @Test
    fun `multiline bigText extracts merchant, item summary, masked card account, and ignores balances`() {
        val notif = Notification().apply {
            extras = Bundle().apply {
                putCharSequence(Notification.EXTRA_TITLE, "支付宝")
                putCharSequence(Notification.EXTRA_TEXT, "付款成功")
                putCharSequence(
                    Notification.EXTRA_BIG_TEXT,
                    "付款成功\n收款方：星巴克\n商品说明：生椰拿铁\n支付方式：招商银行储蓄卡(8888)\n付款金额：¥36.50\n可用余额：¥1200.00"
                )
            }
        }
        val candidates = LedgerNotificationListenerService.extractCandidateContents(notif)
        assertTrue(candidates.isNotEmpty())

        val req = candidates
            .asSequence()
            .filterNot { LedgerNotificationListenerService.isVerificationCodeOrSpam(it) }
            .mapNotNull {
                LedgerNotificationListenerService.parseBillFromText(
                    content = it,
                    pkg = "com.eg.android.AlipayGphone",
                    expenseCategories = expenseDict
                )
            }
            .firstOrNull()

        assertNotNull(req)
        assertEquals("星巴克", req!!.title)
        assertEquals("餐饮", req.category)
        assertEquals(3650L, req.amount)
        assertTrue(req.note!!.startsWith("自动记账："))
        assertTrue("应提取商品说明: ${req.note}", req.note!!.contains("商品：生椰拿铁"))
        assertTrue("应提取脱敏付款方式: ${req.note}", req.note!!.contains("招商银行储蓄卡(尾号****)"))
        assertFalse("商户名不得吞并后续标签", req.title.contains("商品说明"))
        assertFalse("卡尾号明文必须脱敏", req.note!!.contains("8888"))
        assertFalse("余额信息不得混入备注", req.note!!.contains("1200"))
    }

    @Test
    fun `alipay discount and promo footer strips marketing noise and formats discount`() {
        val req = LedgerNotificationListenerService.parseBillFromText(
            content = "支付宝 支付助手：你已向瑞幸咖啡付款 18.00 元（已用消费红包抵扣 2.00 元），获得蚂蚁森林能量",
            pkg = "com.eg.android.AlipayGphone",
            expenseCategories = expenseDict
        )
        assertNotNull(req)
        assertEquals("瑞幸咖啡", req!!.title)
        assertEquals(1800L, req.amount)
        assertEquals("餐饮", req.category)
        assertEquals("自动记账：红包抵扣 ¥2.00", req.note)
        assertFalse(req.note!!.contains("蚂蚁森林"))
    }

    @Test
    fun `bank sms preserves real amounts, masks card tail, and summarizes salary and foreign currency`() {
        val salaryReq = LedgerNotificationListenerService.parseBillFromText(
            content = "95599 【中国农业银行】您尾号6618账户11月25日完成代发工资交易人民币8500.00，当前余额18500.00",
            pkg = "com.android.mms",
            incomeCategories = incomeDict
        )
        assertNotNull(salaryReq)
        assertEquals("农业银行 · 代发工资", salaryReq!!.title)
        assertEquals("工资", salaryReq.category)
        assertEquals("自动记账：农业银行账户(尾号****)", salaryReq.note)
        assertFalse(salaryReq.note!!.contains("6618"))
        assertFalse(salaryReq.note!!.contains("18500"))
        assertFalse(salaryReq.note!!.contains("****.00"))

        val usdBill = AutoLedgerParser.parse(
            content = "【招商银行】您尾号4321信用卡03月15日消费USD 19.99，可用额度USD 5000.00",
            pkg = "com.android.mms",
            exchangeRates = mapOf("CNY" to 1.0, "USD" to 7.25)
        )
        assertNotNull(usdBill)
        assertEquals("招商银行 · 信用卡消费", usdBill!!.request.title)
        assertTrue(usdBill.request.note!!.contains("招商银行信用卡(尾号****)"))
        assertTrue(usdBill.request.note!!.contains("原币 USD 19.99"))
        assertFalse(usdBill.request.note!!.contains("4321"))
        assertFalse(usdBill.request.note!!.contains("5000"))

        val cmbTenpay = LedgerNotificationListenerService.parseBillFromText(
            content = "【招商银行】您尾号 8888 的储蓄卡快捷支付(财付通-星巴克)人民币 36.50 元，当前余额 1200.00 元",
            pkg = "com.cmbchina.pb",
            expenseCategories = expenseDict
        )
        assertNotNull(cmbTenpay)
        assertEquals("星巴克", cmbTenpay!!.title)
        assertEquals("自动记账：招商银行储蓄卡(尾号****) · 快捷支付 · 经财付通", cmbTenpay.note)
    }

    @Test
    fun `refund notifications build clear refund titles and concise notes`() {
        val genericRefund = LedgerNotificationListenerService.parseBillFromText(
            content = "微信支付 退款到账 36.50元",
            pkg = "com.tencent.mm",
            incomeCategories = incomeDict
        )
        assertNotNull(genericRefund)
        assertEquals("income", genericRefund!!.type)
        assertEquals("微信支付 · 退款", genericRefund.title)
        assertEquals("退款", genericRefund.category)
        assertEquals("自动记账：退款到账", genericRefund.note)

        val merchantRefund = LedgerNotificationListenerService.parseBillFromText(
            content = "支付宝 收到星巴克的退款 28.00元",
            pkg = "com.eg.android.AlipayGphone",
            incomeCategories = incomeDict
        )
        assertNotNull(merchantRefund)
        assertEquals("income", merchantRefund!!.type)
        assertEquals("退款 · 星巴克", merchantRefund.title)
        assertEquals("退款", merchantRefund.category)
    }

    @Test
    fun `foreground screen parser extracts payment method, remark, and discount cleanly`() {
        val nowMs = 1_795_527_000_000L
        val parsed = AutoLedgerScreenParser.parse(
            pkg = "com.tencent.mm",
            rawTexts = listOf(
                "支付成功",
                "待张三确认收款",
                "￥",
                "50.00",
                "收款方",
                "张三",
                "转账说明",
                "周末晚饭AA",
                "支付方式",
                "零钱通",
                "立减",
                "￥0.50",
                "完成"
            ),
            expenseCategories = expenseDict,
            nowMs = nowMs
        )
        assertNotNull(parsed)
        assertEquals("转账 · 张三", parsed!!.bill.request.title)
        assertEquals("自动记账：备注：周末晚饭AA · 零钱通 · 立减 ¥0.50", parsed.bill.request.note)
    }

    @Test
    fun `generic titles are blocked from merchant learning and new auto-notes are isolated`() {
        val genericTitles = listOf(
            "微信支付消费",
            "支付宝消费",
            "银行卡消费",
            "招商银行 · 信用卡消费",
            "农业银行 · 代发工资",
            "自动记账：收到款项"
        )
        for (title in genericTitles) {
            assertNull("通用标题不应写入商户记忆: $title", TransactionCategorizer.normalizeMerchantKey(title))
        }

        AutoLedgerCategoryMemory.resetInMemoryForTest()
        AutoLedgerCategoryMemory.warmupFromManualHistoryIfEmpty(
            context = null,
            transactions = listOf(
                CachedTransactionEntity(
                    localId = 1L,
                    type = "expense",
                    amount = 2000L,
                    category = "购物",
                    title = "测试小店",
                    note = "自动记账：微信支付",
                    occurredAt = "2026-12-06T12:00:00+08:00"
                ),
                CachedTransactionEntity(
                    localId = 2L,
                    type = "expense",
                    amount = 3500L,
                    category = "餐饮",
                    title = "手工门店",
                    note = "午饭",
                    occurredAt = "2026-12-06T12:05:00+08:00"
                )
            )
        )
        val learned = AutoLedgerCategoryMemory.lookupMap(null, "expense")
        assertFalse("新格式自动记账记录不得进入冷启动记忆", learned.containsKey("测试小店"))
        assertEquals("餐饮", learned["手工门店"])
    }

    @Test
    fun `formatRowDisplay cleans legacy auto-ledger titles and notes for row display`() {
        val (title1, note1) = AutoLedgerContentExtractor.formatRowDisplay(
            rawTitle = "微信支付自动记账",
            rawNote = "自动记账 (微信支付 - 其他): 微信支付 [3条]微信支付: 已支付¥2.80",
            category = "其他",
            paymentMethod = "微信支付",
            isIncome = false
        )
        assertEquals("微信支付消费", title1)
        assertNull(note1)

        val (title2, note2) = AutoLedgerContentExtractor.formatRowDisplay(
            rawTitle = "星巴克",
            rawNote = "自动记账：商品：生椰拿铁 · 招商银行储蓄卡(尾号****)",
            category = "餐饮",
            paymentMethod = "支付宝",
            isIncome = false
        )
        assertEquals("星巴克", title2)
        assertEquals("商品：生椰拿铁 · 招商银行储蓄卡(尾号****)", note2)
    }
}
