package com.looseleaf.feature.ledger.service

import com.looseleaf.app.utils.CurrencyCatalog
import com.looseleaf.app.utils.FormatUtils

internal data class AutoLedgerExtractedDetails(
    val merchant: String? = null,
    val itemSummary: String? = null,
    val bankLabel: String? = null,
    val cardType: String? = null,
    val hasMaskedCardTail: Boolean = false,
    val fundingAccount: String? = null,
    val txAction: String? = null,
    val intermediaryChannel: String? = null,
    val discountText: String? = null,
    val foreignOriginalText: String? = null,
    val isRefund: Boolean = false,
    val isTransfer: Boolean = false,
    val subChannelTitle: String? = null
)

/**
 * 自动记账结构化摘要与文案提炼器 (AutoLedgerContentExtractor)
 *
 * 将微信、支付宝、云闪付、银行 App 与短信原始通知中的多字段键值、扣款账户、
 * 交易行为、抵扣优惠与外币原币种提炼为干净、可读、非复读前缀的标题与备注：
 * - `title`：优先展示商户 / 转账对象 / 商品或银行具体入账类型，不再输出「XX自动记账」占位文案；
 * - `note`：统一以「自动记账：」开头，仅拼接高价值结构化事实（商品/备注 · 付款账户 · 渠道 · 优惠 · 原币），
 *   绝不原样拷贝 `[N条]`、冗余提示前缀、卡尾号明文、账户余额或营销尾注。
 */
internal object AutoLedgerContentExtractor {

    const val AUTO_NOTE_PREFIX = "自动记账："

    private const val NEXT_LABEL_OR_DELIM =
        """(?=\s+(?:收款方|收款商户|商户名称|商家名称|交易商户|消费商户|对方户名|对方名称|付款方|交易对方|商户|商家|商品说明|商品名称|商品|交易说明|转账说明|备注|附言|交易摘要|摘要|支付方式|付款方式|扣款方式|交易账户|付款账户|扣款账户|交易类型|交易时间|付款时间|转账时间|收款时间|实付金额|付款金额|支付金额|交易金额|转账金额|收款金额|金额|订单号|交易单号|商户单号|当前余额|可用余额|账户余额)\s*[:：]|[\r\n，,。！!？?；;¥￥$€£₩]|$)"""

    private val LABELED_MERCHANT_REGEX = Regex(
        """(?:收款方|收款商户|商户名称|商家名称|交易商户|消费商户|对方户名|对方名称|付款方|交易对方|商户|商家)\s*[:：]\s*([^\r\n:：]{1,32}?)$NEXT_LABEL_OR_DELIM"""
    )

    private val LABELED_ITEM_REGEX = Regex(
        """(商品说明|商品名称|商品|交易说明|转账说明|备注|附言|交易摘要|摘要)\s*[:：]\s*([^\r\n:：]{1,40}?)$NEXT_LABEL_OR_DELIM"""
    )

    private val LABELED_FUNDING_ACCOUNT_REGEX = Regex(
        """(?:支付方式|付款方式|扣款方式|交易账户|付款账户|扣款账户)\s*[:：]\s*([^\r\n:：]{1,36}?)$NEXT_LABEL_OR_DELIM"""
    )

    private val LABELED_TX_TYPE_REGEX = Regex(
        """(?:交易类型|交易方式)\s*[:：]\s*([^\r\n:：]{1,24}?)$NEXT_LABEL_OR_DELIM"""
    )

    private val FROM_ACCOUNT_REGEX = Regex(
        """(?:已从|从)\s*(?:你的|您的)?\s*([^\r\n，。！？；：]{2,32}?)\s*(?:扣款|扣费|扣除|支取)"""
    )

    private val USE_BRACKET_ACCOUNT_REGEX = Regex(
        """使用【([^】]{2,36})】支付"""
    )

    private val BANK_COMPLETED_ACTION_REGEX = Regex(
        """完成([^，。！？；：\n\d]{1,18}?)交易"""
    )

    private val DISCOUNT_CLAUSE_REGEX = Regex(
        """(?:[（(]\s*(?:含|已用|使用|其中|已|本次)?[^（）()]{0,16}|[，,]\s*(?:含|已用|使用|其中)?\s*)(红包抵扣|消费红包抵扣|立减金抵扣|优惠券抵扣|立减|已立减|满减|优惠|已优惠)\s*[:：为]?\s*[¥￥]?\s*([0-9]+(?:\.[0-9]{1,2})?)\s*元?(?:\s*[）)])?"""
    )

    private val CARD_TAIL_REGEX = Regex("""尾号\s*\*{0,4}\d{4}""")
    private val CARD_PAREN_TAIL_REGEX = Regex("""(?<=储蓄卡|信用卡|借记卡|银行卡|账户|银行)\s*[(（]\s*\*{0,4}\d{4}\s*[)）]""")
    private val CARD_BRACKET_TAIL_REGEX = Regex("""【([^】]*?)\s*[(（]\s*\*{0,4}\d{4}\s*[)）]】""")
    private val LONG_DIGITS_REGEX = Regex("""(?<![\d.¥￥$])\d{6,}(?!\.\d)(?!\s*[元块])""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val IGNORED_ITEM_VALUES = setOf(
        "添加转账说明", "转账", "消费", "支出", "付款", "支付", "收款", "无", "暂无"
    )

    private val GENERIC_AUTO_TITLES = setOf(
        "自动记账",
        "自动记账: 收到款项",
        "自动记账：收到款项",
        "微信支付自动记账",
        "支付宝自动记账",
        "银行卡自动记账",
        "微信支付消费",
        "微信支付收款",
        "支付宝消费",
        "支付宝收款",
        "支付宝自动扣款",
        "微信自动扣款",
        "银行卡消费",
        "银行卡入账",
        "银行卡转账",
        "花呗消费",
        "余额宝消费",
        "亲情卡消费",
        "云闪付消费",
        "京东支付",
        "抖音支付",
        "自动消费",
        "收款入账",
        "转账收款",
        "免密支付",
        "退款入账"
    )

    private val BOILERPLATE_SUBTITLE_REGEX = Regex(
        """^(?:已支付|已付款|付款成功|支付成功|已收款|收款成功|微信支付收款|支付宝收款|支付宝支付成功|微信转账已收钱|微信转账|微信支付|支付宝|银行卡|财付通|云闪付|银联|支付宝转账成功)\s*[¥￥$]?\s*\d*(?:\.\d{1,2})?\s*元?$"""
    )

    private val LEADING_BADGE_AND_CHANNEL_REGEX = Regex(
        """^(?:(?:微信支付|支付宝|财付通|云闪付|银联|银行卡)(?:\s+|[:：]\s*|(?=\[\d+条\]))|\[\d+条\]\s*)+"""
    )

    fun isAutoLedgerNote(note: String?): Boolean {
        val trimmed = note?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return trimmed.startsWith("自动记账 (") ||
            trimmed.startsWith("自动记账：") ||
            trimmed.startsWith("自动记账:") ||
            trimmed.startsWith("自动记账 ·") ||
            trimmed == "自动记账"
    }

    fun maskSensitiveText(raw: String): String {
        var text = CARD_TAIL_REGEX.replace(raw, "尾号****")
        text = CARD_PAREN_TAIL_REGEX.replace(text, "(尾号****)")
        text = CARD_BRACKET_TAIL_REGEX.replace(text, "【$1(尾号****)】")
        text = LONG_DIGITS_REGEX.replace(text, "****")
        return text
    }

    fun extractFromNotification(
        rawContent: String,
        sanitized: String,
        channelGroup: NotificationChannelGroup,
        bankLabel: String?,
        merchantFromTemplate: String?,
        fallbackMerchant: String?,
        paymentMethod: String,
        isTransfer: Boolean,
        currency: String,
        originalAmountCents: Long,
        matchedType: String
    ): AutoLedgerExtractedDetails {
        val labeledMerchant = LABELED_MERCHANT_REGEX.find(rawContent)?.let { m ->
            AutoLedgerParser.sanitizeMerchant(m.groupValues[1])
        }
        val merchant = AutoLedgerParser.sanitizeMerchant(merchantFromTemplate)
            ?: labeledMerchant
            ?: fallbackMerchant

        val itemSummary = extractItemSummary(rawContent, merchant)
        val cardType = detectCardType(rawContent)
        val hasMaskedCardTail = CARD_TAIL_REGEX.containsMatchIn(rawContent) ||
            CARD_PAREN_TAIL_REGEX.containsMatchIn(rawContent) ||
            CARD_BRACKET_TAIL_REGEX.containsMatchIn(rawContent)

        val labeledFunding = LABELED_FUNDING_ACCOUNT_REGEX.find(rawContent)?.groupValues?.get(1)
            ?: FROM_ACCOUNT_REGEX.find(rawContent)?.groupValues?.get(1)
            ?: USE_BRACKET_ACCOUNT_REGEX.find(rawContent)?.groupValues?.get(1)

        val fundingAccount = resolveFundingAccount(
            rawFunding = labeledFunding,
            sanitized = sanitized,
            bankLabel = bankLabel,
            cardType = cardType,
            hasMaskedCardTail = hasMaskedCardTail
        )

        val txAction = extractTxAction(rawContent, sanitized, isTransfer, matchedType)
        val intermediaryChannel = detectIntermediaryChannel(sanitized)
        val discountText = extractDiscountText(rawContent)
        val foreignOriginalText = if (CurrencyCatalog.isForeign(currency) && originalAmountCents > 0L) {
            "${CurrencyCatalog.infoOf(currency).code} ${CurrencyCatalog.formatAmount(originalAmountCents, currency, includeSymbol = false)}"
        } else {
            null
        }
        val isRefund = sanitized.contains("退款") || sanitized.contains("退货") || sanitized.contains("退汇")
        val subChannelTitle = detectSubChannelTitle(sanitized, channelGroup, fundingAccount)

        return AutoLedgerExtractedDetails(
            merchant = merchant,
            itemSummary = itemSummary,
            bankLabel = bankLabel,
            cardType = cardType,
            hasMaskedCardTail = hasMaskedCardTail,
            fundingAccount = fundingAccount,
            txAction = txAction,
            intermediaryChannel = intermediaryChannel,
            discountText = discountText,
            foreignOriginalText = foreignOriginalText,
            isRefund = isRefund,
            isTransfer = isTransfer,
            subChannelTitle = subChannelTitle
        )
    }

    fun buildTitle(
        details: AutoLedgerExtractedDetails,
        type: String,
        paymentMethod: String,
        channelGroup: NotificationChannelGroup
    ): String {
        val merchant = details.merchant
        val bankLabel = details.bankLabel

        if (details.isRefund) {
            return when {
                merchant != null -> "退款 · $merchant"
                bankLabel != null -> "$bankLabel · 退款"
                paymentMethod == "支付宝" -> "支付宝 · 退款"
                paymentMethod == "微信支付" -> "微信支付 · 退款"
                else -> "退款入账"
            }
        }

        if (type == "income") {
            val bankAction = details.txAction?.takeIf {
                it in setOf("代发工资", "工资入账", "转存", "他行来账", "行内来账", "跨行来账", "跨行转入", "他行转入", "网联来账", "银联代付", "银联入账", "结息", "退汇")
            }
            return when {
                details.isTransfer && merchant != null -> "收到转账 · $merchant"
                merchant != null -> "收到款项 · $merchant"
                bankLabel != null && bankAction != null -> "$bankLabel · $bankAction"
                bankLabel != null -> "$bankLabel · 入账"
                bankAction != null -> bankAction
                details.isTransfer && paymentMethod == "微信支付" -> "微信转账收款"
                details.isTransfer -> "转账收款"
                paymentMethod == "支付宝" -> "支付宝收款"
                paymentMethod == "微信支付" -> "微信支付收款"
                paymentMethod == "银行卡" -> "银行卡入账"
                else -> "收款入账"
            }
        }

        val itemTitle = details.itemSummary
            ?.substringAfter('：', details.itemSummary)
            ?.trim()
            ?.takeIf { it.length in 2..20 && !it.contains("¥") && !it.contains("￥") }

        val walletIntermediary = when (details.intermediaryChannel) {
            "财付通", "微信支付" -> "微信支付"
            "支付宝" -> "支付宝"
            else -> null
        }

        return when {
            details.isTransfer && merchant != null -> "转账 · $merchant"
            merchant != null -> merchant
            itemTitle != null -> itemTitle
            details.isTransfer && (channelGroup == NotificationChannelGroup.WECHAT || channelGroup == NotificationChannelGroup.WECHAT_SCREEN || paymentMethod == "微信支付") -> "微信转账"
            details.isTransfer && (channelGroup == NotificationChannelGroup.ALIPAY || channelGroup == NotificationChannelGroup.ALIPAY_SCREEN || paymentMethod == "支付宝") -> "支付宝转账"
            details.isTransfer && bankLabel != null -> "$bankLabel · 转账"
            details.isTransfer -> "银行卡转账"
            details.txAction == "自动扣款" -> when (paymentMethod) {
                "支付宝" -> "支付宝自动扣款"
                "微信支付" -> "微信自动扣款"
                else -> if (bankLabel != null) "$bankLabel · 自动扣款" else "自动扣款"
            }
            details.txAction == "免密支付" -> if (bankLabel != null) "$bankLabel · 免密支付" else "免密支付"
            details.subChannelTitle != null -> details.subChannelTitle
            bankLabel != null && walletIntermediary != null -> "$bankLabel · $walletIntermediary"
            bankLabel != null && details.cardType != null -> "$bankLabel · ${details.cardType}消费"
            bankLabel != null && !details.txAction.isNullOrBlank() -> "$bankLabel · ${details.txAction}"
            bankLabel != null -> "$bankLabel · 消费"
            paymentMethod == "微信支付" -> "微信支付消费"
            paymentMethod == "支付宝" -> "支付宝消费"
            paymentMethod == "银行卡" -> "银行卡消费"
            else -> "自动消费"
        }
    }

    fun buildNote(
        details: AutoLedgerExtractedDetails,
        paymentMethod: String,
        channelGroup: NotificationChannelGroup,
        title: String
    ): String {
        val parts = ArrayList<String>(5)

        fun appendPart(candidate: String?) {
            val clean = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val bare = clean.substringAfter('：', clean).trim()
            if (clean == title || bare == title) return
            if (parts.any { existing ->
                    existing == clean ||
                        existing.contains(clean, ignoreCase = true) ||
                        clean.contains(existing, ignoreCase = true)
                }
            ) {
                return
            }
            parts.add(clean)
        }

        appendPart(details.itemSummary)

        val fundingPart = details.fundingAccount?.takeIf { acc ->
            !title.contains(acc)
        }
        appendPart(fundingPart)

        val actionPart = details.txAction?.takeIf { act ->
            !title.contains(act) && fundingPart?.contains(act) != true
        }
        appendPart(actionPart)

        if (details.bankLabel != null && details.intermediaryChannel != null) {
            val channelText = when (details.intermediaryChannel) {
                "财付通" -> "经财付通"
                else -> "经${details.intermediaryChannel}"
            }
            if (!title.contains(details.intermediaryChannel) && fundingPart?.contains(details.intermediaryChannel) != true) {
                appendPart(channelText)
            }
        }

        appendPart(details.discountText)
        details.foreignOriginalText?.let { appendPart("原币 $it") }

        val summary = if (parts.isNotEmpty()) {
            parts.joinToString(" · ")
        } else {
            when (channelGroup) {
                NotificationChannelGroup.UNIONPAY -> "云闪付"
                NotificationChannelGroup.WECHAT,
                NotificationChannelGroup.WECHAT_SCREEN -> "微信支付"
                NotificationChannelGroup.ALIPAY,
                NotificationChannelGroup.ALIPAY_SCREEN -> "支付宝"
                NotificationChannelGroup.BANK_APP,
                NotificationChannelGroup.BANK_SMS -> details.bankLabel ?: "银行卡"
                NotificationChannelGroup.E_COMMERCE -> details.subChannelTitle ?: paymentMethod.ifBlank { "消费平台" }
            }
        }

        return maskSensitiveText("$AUTO_NOTE_PREFIX$summary".replace(WHITESPACE_REGEX, " ").trim())
    }

    /**
     * 清爽化列表单行的展示标题与副标题摘要，兼顾「自动记账：」新格式与历史「自动记账 (...):」旧数据。
     */
    fun formatRowDisplay(
        rawTitle: String,
        rawNote: String?,
        category: String,
        paymentMethod: String?,
        isIncome: Boolean
    ): Pair<String, String?> {
        val cleanPm = paymentMethod?.trim().orEmpty().takeIf { it.isNotEmpty() && it != "其他" }
        val trimmedTitle = rawTitle.trim()
        val displayTitle = when (trimmedTitle) {
            "微信支付自动记账" -> if (isIncome) "微信支付收款" else "微信支付消费"
            "支付宝自动记账" -> if (isIncome) "支付宝收款" else "支付宝消费"
            "银行卡自动记账" -> if (isIncome) "银行卡入账" else "银行卡消费"
            "自动记账", "自动记账: 收到款项", "自动记账：收到款项" -> when {
                cleanPm != null -> if (isIncome) "${cleanPm}收款" else "${cleanPm}消费"
                else -> if (isIncome) "收款入账" else "自动消费"
            }
            "" -> cleanPm?.let { if (isIncome) "${it}收款" else "${it}消费" } ?: category.ifBlank { "未命名账目" }
            else -> if (!isAutoLedgerNote(rawNote) && trimmedTitle == category && !rawNote.isNullOrBlank()) {
                rawNote.trim()
            } else {
                trimmedTitle
            }
        }

        val trimmedNote = rawNote?.trim().orEmpty()
        if (trimmedNote.isEmpty()) return displayTitle to null

        if (!isAutoLedgerNote(trimmedNote)) {
            return displayTitle to trimmedNote.takeIf { it != displayTitle && it != category }
        }

        var stripped = trimmedNote
            .replace(Regex("""^自动记账\s*(?:\([^)]*\))?\s*[:：·]?\s*"""), "")
            .trim()
        stripped = LEADING_BADGE_AND_CHANNEL_REGEX.replace(stripped, "").trim()

        if (stripped.isEmpty() ||
            stripped == displayTitle ||
            stripped == cleanPm ||
            stripped == category ||
            BOILERPLATE_SUBTITLE_REGEX.matches(stripped)
        ) {
            return displayTitle to null
        }

        return displayTitle to stripped
    }

    private fun extractItemSummary(rawContent: String, merchant: String?): String? {
        val match = LABELED_ITEM_REGEX.find(rawContent) ?: return null
        val label = match.groupValues[1]
        var value = match.groupValues[2]
            .trim('：', ':', ' ', '，', ',', '。', '-', '—')
            .replace(WHITESPACE_REGEX, " ")
        if (value.length < 2 || value.length > 36) return null
        if (value in IGNORED_ITEM_VALUES) return null
        if (merchant != null && value == merchant) return null
        if (Regex("""^[¥￥$]?\s*\d+(?:\.\d{1,2})?\s*元?$""").matches(value)) return null
        value = maskSensitiveText(value)
        val prefix = when {
            label.contains("商品") -> "商品："
            label.contains("摘要") -> "摘要："
            else -> "备注："
        }
        return "$prefix$value"
    }

    private fun detectCardType(rawContent: String): String? = when {
        rawContent.contains("信用卡") || rawContent.contains("贷记卡") -> "信用卡"
        rawContent.contains("储蓄卡") -> "储蓄卡"
        rawContent.contains("借记卡") -> "借记卡"
        else -> null
    }

    private fun resolveFundingAccount(
        rawFunding: String?,
        sanitized: String,
        bankLabel: String?,
        cardType: String?,
        hasMaskedCardTail: Boolean
    ): String? {
        val explicit = rawFunding
            ?.trim('：', ':', ' ', '，', ',', '。', '【', '】')
            ?.replace(WHITESPACE_REGEX, " ")
            ?.takeIf { it.length in 2..36 }
        if (explicit != null) {
            return maskSensitiveText(explicit)
        }

        if (bankLabel != null) {
            val suffixCard = cardType ?: if (hasMaskedCardTail) "账户" else null
            if (suffixCard != null && hasMaskedCardTail) {
                return "$bankLabel$suffixCard(尾号****)"
            }
            if (cardType != null) {
                return "$bankLabel$cardType"
            }
            if (hasMaskedCardTail) {
                return "$bankLabel(尾号****)"
            }
            return bankLabel
        }

        if (cardType != null && hasMaskedCardTail) {
            return "$cardType(尾号****)"
        }

        return when {
            sanitized.contains("花呗") -> "花呗"
            sanitized.contains("亲情卡") -> "亲情卡"
            sanitized.contains("余额宝") -> "余额宝"
            sanitized.contains("零钱通") -> "零钱通"
            sanitized.contains("微信零钱") || (sanitized.contains("零钱") && !sanitized.contains("零钱通")) -> "零钱"
            else -> null
        }
    }

    private fun extractTxAction(
        rawContent: String,
        sanitized: String,
        isTransfer: Boolean,
        matchedType: String
    ): String? {
        LABELED_TX_TYPE_REGEX.find(rawContent)?.groupValues?.get(1)?.trim()?.takeIf { it.length in 2..16 }?.let {
            return it
        }
        BANK_COMPLETED_ACTION_REGEX.find(sanitized)?.groupValues?.get(1)?.trim()?.takeIf { it.length in 2..16 }?.let {
            return it
        }
        return when {
            sanitized.contains("代发工资") -> "代发工资"
            sanitized.contains("工资入账") -> "工资入账"
            sanitized.contains("自动扣款") || sanitized.contains("定期扣款") || sanitized.contains("连续包月") -> "自动扣款"
            sanitized.contains("免密支付") -> "免密支付"
            sanitized.contains("退款到账") || sanitized.contains("退款成功") || sanitized.contains("收到退款") -> "退款到账"
            sanitized.contains("快捷支付") -> "快捷支付"
            sanitized.contains("刷卡消费") || sanitized.contains("POS消费") -> "刷卡消费"
            sanitized.contains("扫码付款") || sanitized.contains("扫码支付") -> "扫码支付"
            sanitized.contains("网上支付") -> "网上支付"
            sanitized.contains("对方已收款") || sanitized.contains("朋友已收款") || sanitized.contains("好友已收款") -> "对方已收款"
            sanitized.contains("转账到账") || sanitized.contains("转账收款") -> "转账到账"
            isTransfer && matchedType == "income" -> "好友转账收款"
            isTransfer -> "转账"
            else -> null
        }
    }

    private fun detectIntermediaryChannel(sanitized: String): String? = when {
        sanitized.contains("财付通") -> "财付通"
        sanitized.contains("微信支付") || sanitized.contains("微信转账") -> "微信支付"
        sanitized.contains("支付宝") -> "支付宝"
        sanitized.contains("云闪付") -> "云闪付"
        sanitized.contains("抖音支付") -> "抖音支付"
        sanitized.contains("京东支付") || sanitized.contains("网银在线") -> "京东支付"
        sanitized.contains("美团支付") -> "美团支付"
        else -> null
    }

    private fun extractDiscountText(rawContent: String): String? {
        val m = DISCOUNT_CLAUSE_REGEX.find(rawContent) ?: return null
        val kindRaw = m.groupValues[1]
        val yuanRaw = m.groupValues[2]
        val cents = AutoLedgerParser.parseYuanStringToCents(yuanRaw) ?: return null
        val normalizedKind = when {
            kindRaw.contains("红包") -> "红包抵扣"
            kindRaw.contains("立减金") -> "立减金抵扣"
            kindRaw.contains("优惠券") -> "优惠券抵扣"
            kindRaw.contains("满减") -> "满减"
            kindRaw.contains("立减") -> "立减"
            else -> "优惠"
        }
        return "$normalizedKind ${FormatUtils.centsToYuanString(cents, includeSymbol = true)}"
    }

    private fun detectSubChannelTitle(
        sanitized: String,
        channelGroup: NotificationChannelGroup,
        fundingAccount: String?
    ): String? = when {
        fundingAccount == "花呗" || sanitized.contains("花呗") -> "花呗消费"
        fundingAccount == "余额宝" || sanitized.contains("余额宝") -> "余额宝消费"
        fundingAccount == "亲情卡" || sanitized.contains("亲情卡") -> "亲情卡消费"
        channelGroup == NotificationChannelGroup.UNIONPAY || sanitized.contains("云闪付") -> "云闪付消费"
        sanitized.contains("京东支付") -> "京东支付"
        sanitized.contains("抖音支付") -> "抖音支付"
        else -> null
    }
}
