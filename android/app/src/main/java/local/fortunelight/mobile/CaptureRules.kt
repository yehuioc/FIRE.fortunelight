package local.fortunelight.mobile

import java.math.BigDecimal
import java.security.MessageDigest

/** Conservative, local rules. Unknown wording stays out of automatic bookkeeping. */
object CaptureRules {
    private val wallets = mapOf("com.tencent.mm" to Source.WECHAT, "com.eg.android.AlipayGphone" to Source.ALIPAY)
    private val banks = setOf("com.icbc", "com.chinamworld.main", "com.chinamworld.bocmbci", "cmb.pb",
        "com.android.bankabc", "com.bankcomm.Bankcomm")
    private val smsApps = setOf("com.android.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging")
    private val bankSenders = setOf("95588", "95533", "95566", "95555", "95599", "95559", "95580", "95595")
    private val bankBrands = setOf("工商银行", "建设银行", "中国银行", "招商银行", "农业银行", "交通银行", "邮储银行", "光大银行")
    private val paymentSuccess = Regex("支付成功|付款成功|交易成功|消费成功|扣款成功|已成功支付|成功支付|成功付款|成功消费")
    private val bankDebit = Regex("(?:消费|支出|扣款)(?:\\([^)]{0,30}\\)|（[^）]{0,30}）)?\\s*(?:人民币|CNY|RMB|[¥￥])", RegexOption.IGNORE_CASE)
    private val refundSuccess = Regex("退款成功|退款到账|已退款|退回成功|退款入账")
    private val incomeSuccess = Regex("收款到账|收款成功|成功收款|(?:微信支付|支付宝)收款(?=\\s*(?:人民币|[¥￥]|[0-9]))|收入到账|收入人民币|工资入账|工资到账")
    private val transfer = Regex("转账|转入|转出|还款|还贷|信用卡还款|充值|提现|红包|理财|基金|证券|借款|贷款")
    private val incomplete = Regex("待支付|等待支付|待付款|支付中|处理中|支付失败|付款失败|交易失败|未支付|未付款|没有支付成功|没有付款成功|未能|未成功|不成功|尚未|退款中|退款申请|待退款|退款失败|转账中|待收款|等待收款|已取消|交易关闭|扫码支付|立即付款|请支付|请付款")
    private val irrelevant = Regex("验证码|动态密码|校验码|一次性密码|营销|优惠券|限时抢|免息额度|贷款额度|可用额度|还款提醒|账单日|到期提醒|成功后|成功可|消费满|支付满|成功即可")
    private val number = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?"
    private val money = Regex("(?:[¥￥]|人民币|RMB|CNY)\\s*($number)(?![0-9.,])|(?<![0-9.,-])($number)\\s*元", RegexOption.IGNORE_CASE)
    // Short receipts are notifications, never chat history or arbitrary page text.
    private val paidNotice = Regex("""(?:已支付|已付款|使用零钱支付|使用零钱通支付)\s*[:：]?\s*(?:(?:[¥￥]|人民币)\s*($number)元?|($number)元)[。！]?""")
    private val labelledMoney = Regex("(?:支付金额|付款金额|消费金额|支出金额|交易金额|收款金额|收入金额|退款金额|实付金额|实付款|实付|金额)\\s*[:：]?\\s*(?:[¥￥]|人民币|RMB|CNY)?\\s*($number)(?![0-9.,])", RegexOption.IGNORE_CASE)

    fun parseScreen(packageName: String, texts: List<String>, observedAt: Long, eventId: String): Observation? {
        val source = wallets[packageName] ?: return null // bank screens have too many unrelated amounts
        val lines = texts.take(150).map { it.trim().take(500) }.filter { it.isNotEmpty() }
        // An exact result heading plus a detail field is required: chat messages alone are not a payment page.
        val heading = lines.any { it in setOf("支付成功", "付款成功", "交易成功", "退款成功", "退款到账", "收款成功", "转账成功", "还款成功") }
        val detail = lines.any { Regex("^(?:商户|商户名称|商家|商品|收款方|付款方|支付金额|实付金额|付款金额|交易单号|微信支付单号|支付宝交易号|支付方式|付款方式|退款金额|原交易单号)(?:[:：].*)?$").matches(it) }
        if (!heading || !detail) return null
        // Ignore unrelated buttons below a verified result, never a failure or pending state.
        return parse(source, lines.filterNot { it == "扫码支付" || it == "立即付款" }.joinToString("\n"), observedAt, eventId)
    }

    private val wechatTitles = setOf("微信支付","微信支付凭证","收付款","微信收款助手")
    private val aliTitles = setOf("交易提醒","支付宝","支付宝支付","支付助手","收款到账通知","交易通知","支付通知","账单通知")
    private val resultTitles = setOf("支付成功","付款成功","退款成功","收款到账","微信支付成功","支付宝支付成功")
    private val sensitive = Regex("验证码|动态密码|校验码|一次性密码|登录码|口令|密码|OTP|安全码|授权码|校验信息", RegexOption.IGNORE_CASE)
    private val forecast = Regex("(?:如|若|如果|假如|假设|当)(?:您|你)?(?:已|已完成|本次)?(?:支付|付款|消费|扣款|交易|收款|转账)|支付成功后|付款成功后|交易成功后|成功后即可|未实际扣款|不会扣款|测试消息|模拟交易|预计|将于|即将|计划扣款|累计消费|本期账单|本月消费|月度账单|账单金额|待确认|待扣款|预授权|未扣款|未完成|撤销|冲正|没有支付|未消费|尚未付款|未付款|支付未成功|请勿|支付后|支付前|付款后|消费后|即可获|可获得|可领取|待领取|预约成功")
    private val hidden = Regex("""[\u200b\u200e\u200f\ufeff]""")
    fun clean(value: String) = value.replace(hidden,"").replace('\u00a0',' ').replace('\u3000',' ').trim()
    fun sensitive(body: String) = sensitive.containsMatchIn(body)
    fun isBankApp(pkg: String) = pkg in banks
    fun sourceOf(pkg: String): Source? = wallets[pkg] ?: if (pkg in banks || pkg in smsApps) Source.BANK else null
    fun trusted(pkg: String, title: String): Boolean {
        val t = clean(title)
        return when (wallets[pkg]) {
            Source.WECHAT -> t in wechatTitles || t in resultTitles
            Source.ALIPAY -> t in aliTitles || t in resultTitles
            else -> pkg in banks || (pkg in smsApps && (t.removePrefix("+86") in bankSenders ||
                bankBrands.any { t in setOf(it,"【$it】","[$it]") }))
        }
    }

    // Separate a completed transaction clause from an optional action, offer or balance.
    // Never select the first number out of arbitrary text or strip a second transaction.
    private val separator = Regex("""[，。；！!;\n]|,(?![0-9]{3}(?:\D|$))""")
    private val secondary = Regex("""^(?:(?:点击|点此|立即|前往|去)?(?:查看|查阅|了解|查询)(?:详情|明细|账单|订单|交易详情|支付详情|交易明细|更多)?|(?:领最高|最高可领|可领|已优惠|本次优惠|已节省|本次立减|立减|满减|奖励|积分|去领取|领取|送你|余额|账户余额|可用余额|卡余额|可用额度).*)$""")
    private val another = Regex("支付成功|付款成功|已支付|已付款|支出|消费|扣款|付款金额|交易金额|实付|退款|退回|收入|到账|转账|还款|充值|已提现|提现成功|交易失败")
    private fun primary(text: String): String {
        val parts = text.split(separator).map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        while (parts.size > 1 && secondary.matches(parts.last()) && !another.containsMatchIn(parts.last())) parts.removeAt(parts.lastIndex)
        return if (parts.size == 1) parts[0] else text
    }
    private val cny = """(?:(?:人民币|[¥￥]|CNY|RMB)\s*($number)(?:\s*元)?|($number)\s*元)"""
    private val spend = Regex("""(?:[你您](?:好[，,]?)?\s*)?(?:有一笔\s*$cny\s*(?:的)?支出|(?:本次|本笔|本次交易|本笔交易|交易)?(?:支出|消费|扣款|已扣款|已支付|已付款|支付成功|付款成功|消费成功|扣款成功|成功支付|成功付款|成功消费|使用零钱支付|使用零钱通支付)\s*[:：]?\s*$cny|(?:已)?向[^，,。\n]{1,40}?(?:支付|付款)(?:成功)?\s*$cny)""")
    private val bankLeg = Regex("""(?:您(?:的)?)?(?:尾号|卡号后四位)\s*[0-9]{4}\s*(?:的)?(?:信用|储蓄|借记)?卡\s*(?:(?:于)?[0-9]{1,2}月[0-9]{1,2}日\s*[0-9]{1,2}[:：][0-9]{2}\s*)?(?:POS)?(?:支出|消费|扣款)\s*[（(](?:消费)?(支付宝|微信支付|财付通)(?:[-－—]([^()（）\r\n]{1,60}))?[)）]\s*$cny(?:【[^】]{2,12}银行】)?""")
    private val reviewSignal = Regex("收入|收款|到账|退款|退回|转账|支付金额|付款金额|交易金额|消费金额|扣款金额|交易提醒|交易通知|消费提醒|动账提醒|动账通知|本次交易|本笔交易|已扣|已付|实付|支出|入账|付款|扣款|消费|支付")
    private val notTrade = Regex("已退款|未付款|余额|额度|优惠|折扣|返现|领取|领券|提现|积分|奖励|话费|广告|营销|最低|最高|账单|应还|待还|账单日|满减|预估|开通|限时|到账提醒设置|请|可享|月度|周报|汇总|合计|累计|补贴|红包|优惠券|包裹|物流|签收")
    private val truncated = Regex("""…|\.{3}|[0-9]\.$""")
    fun isCut(body: String) = truncated.containsMatchIn(body)
    private val nonCny = Regex("美元|美金|港币|港元|日元|欧元|外币|USD|HKD|EUR|JPY|[$€]",RegexOption.IGNORE_CASE)

    fun parseNotification(packageName: String, title: String, text: String, observedAt: Long, eventId: String): Observation? {
        val source = sourceOf(packageName) ?: return null
        if (!trusted(packageName,title)) return null
        val t = clean(title)
        val body = clean(text)
        if (body.isEmpty() || body.length > 4000 || truncated.containsMatchIn(body) || sensitive(body) || incomplete.containsMatchIn(body) ||
            forecast.containsMatchIn(body) || nonCny.containsMatchIn(body)) return null
        if (source != Source.BANK && t in resultTitles) {
            if (!Regex("支付金额|实付金额|付款金额|商户[:：]|交易单号|退款金额|收款金额").containsMatchIn(body)) return null
            return parse(source,"$t\n$body",observedAt,eventId)?.copy(reliable=false)
        }
        val main = primary(body)
        if (unsafeNotice(main)) return null
        if (source == Source.BANK) {
            val m = bankLeg.matchEntire(main)
            if (m != null) {
                val amount = cents(m.groups[3]?.value ?: m.groupValues[4]) ?: return null
                val wallet = if (m.groupValues[1]=="支付宝") Source.ALIPAY else Source.WECHAT
                return Observation(source,observedAt,amount,safeMerchant(m.groupValues[2],source),
                    Kind.EXPENSE,false,eventId,fundingWallet=wallet)
            }
            // Keep complete bank details for order/merchant extraction.
            return parse(source,if (packageName in banks) t.take(80)+"\n"+body else body,observedAt,eventId)
        }
        if (!transfer.containsMatchIn(main) && !refundSuccess.containsMatchIn(main)) {
            val m = spend.matchEntire(main) ?: paidNotice.matchEntire(main)
            if (m != null) {
                if (money.findAll(main).take(2).count() > 1) return null
                val amount = cents(m.groupValues.drop(1).first { it.isNotEmpty() }) ?: return null
                return Observation(source,observedAt,amount,safeMerchant("",source),Kind.EXPENSE,true,eventId)
            }
        }
        if (main.startsWith("已支付") || main.startsWith("已付款") ||
            (t=="交易提醒" && main.contains("有一笔"))) return null
        return parse(source,main,observedAt,eventId)
    }

    // A single labelled but unclassified amount is a question, never a booked spend.
    fun candidate(pkg: String,title: String,text: String,time: Long,event: String): Observation? {
        val source = sourceOf(pkg) ?: return null
        val original = clean(text)
        if (truncated.containsMatchIn(original) || sensitive(original) || incomplete.containsMatchIn(original) ||
            forecast.containsMatchIn(original) || nonCny.containsMatchIn(original)) return null
        val body = primary(original)
        if (!trusted(pkg,title) || clean(title) in resultTitles || body.length !in 1..4000 || unsafeNotice(body) ||
            notTrade.containsMatchIn(body) || !reviewSignal.containsMatchIn(body)) return null
        val coins = money.findAll(body).toList()
        if (coins.size > 1) return null
        val amounts = (coins.map { it.groups[1]?.value ?: it.groupValues[2] } +
            labelledMoney.findAll(body).map { it.groupValues[1] }).mapNotNull(::cents).distinct()
        val amount = amounts.singleOrNull() ?: return null
        val kind = when {
            transfer.containsMatchIn(body) -> Kind.TRANSFER
            body.contains("退款") || body.contains("退回") -> Kind.REFUND
            else -> Kind.UNKNOWN
        }
        return Observation(source,time,amount,safeMerchant("",source),kind,false,event)
    }

    internal fun unsafeNotice(body: String) = sensitive(body) || incomplete.containsMatchIn(body) || forecast.containsMatchIn(body) ||
        (irrelevant.containsMatchIn(body) && irrelevant.containsMatchIn(primary(body)))

    private fun parse(source: Source, body: String, observedAt: Long, eventId: String): Observation? {
        if (unsafeNotice(body) || truncated.containsMatchIn(body) || nonCny.containsMatchIn(body)) return null
        val expenseSignal = paymentSuccess.containsMatchIn(body) || (source == Source.BANK && bankDebit.containsMatchIn(body))
        val incomeSignal = incomeSuccess.containsMatchIn(body)
        val transferSignal = Regex("(?:转账|还款|还贷|充值|提现|借款|贷款)(?:成功|到账)|成功(?:转账|还款|还贷|充值|提现)").containsMatchIn(body)
        if (expenseSignal && incomeSignal) return null
        val kind = when {
            refundSuccess.containsMatchIn(body) -> Kind.REFUND
            transfer.containsMatchIn(body) -> if (expenseSignal || incomeSignal || transferSignal) Kind.TRANSFER else return null
            expenseSignal -> Kind.EXPENSE
            incomeSignal -> Kind.INCOME
            else -> return null
        }
        val amounts = (money.findAll(body).map { it.groups[1]?.value ?: it.groups[2]!!.value } +
            labelledMoney.findAll(body).map { it.groupValues[1] }).mapNotNull(::cents).toSet()
        if (amounts.isEmpty()) return null
        val amount = amounts.singleOrNull()
        val evidence = extractOrder(source, body, original = false, refund = kind == Kind.REFUND)
        val original = if (kind == Kind.REFUND) extractOrder(source, body, original = true) else null
        val merchant = merchant(body, source)
        // A wallet-funded card alert is a funding leg, not evidence of a second independent expense.
        val walletFunding = source == Source.BANK && Regex("微信|财付通|支付宝").containsMatchIn(body)
        val independentCard = source != Source.BANK || kind != Kind.EXPENSE ||
            (Regex("POS(?:刷卡)?(?:消费|支付)|刷卡(?:消费|支付|支出|成功)", RegexOption.IGNORE_CASE).containsMatchIn(body) && merchant != "银行交易")
        return Observation(source, observedAt, amount, merchant, kind,
            amount != null && kind != Kind.TRANSFER && !walletFunding && independentCard, eventId, evidence, original,
            extractOrder(source, body, original = false, refund = kind == Kind.REFUND, portable = true))
    }

    private fun cents(value: String): Long? = try {
        BigDecimal(value.replace(",", "")).movePointRight(2).longValueExact().takeIf { it in 1..99_999_999_999L }
    } catch (_: ArithmeticException) { null } catch (_: NumberFormatException) { null }

    private fun merchant(body: String, source: Source): String {
        val match = Regex("(?:^|\\n)(?:交易商户|商户名称|商户|商家|商品)\\s*[:：]\\s*([^\\n]+)").find(body)
            ?: Regex("(?:^|\\n)(?:交易商户|商户名称|商户|商家|商品)\\s*\\n([^\\n]+)").find(body)
        return safeMerchant(match?.groupValues?.get(1).orEmpty(), source)
    }

    internal fun safeMerchant(value: String, source: Source): String {
        val fallback = when (source) { Source.WECHAT -> "微信支付"; Source.ALIPAY -> "支付宝"; Source.BANK -> "银行交易"; Source.MANUAL -> "手动记录" }
        val clean = value.trim().replace(Regex("\\s+"), " ")
        if (clean.isBlank() || clean.length > 60 || Regex("[\\p{Cntrl}]|[0-9]{6,}|https?://|@|身份证|卡号|尾号|手机号|电话|地址|验证码|账户|账号|微信号|支付单号|交易单号|订单号").containsMatchIn(clean)) return fallback
        return clean
    }

    private fun extractOrder(source: Source, body: String, original: Boolean, refund: Boolean = false, portable: Boolean = false): String? {
        val label = if (original) "(?:原交易单号|原交易订单号|原支付单号|原支付宝交易号|原微信支付单号)"
            else if (refund) "(?:微信退款单号|支付宝退款交易号|退款交易号|银行退款流水号|退款单号)"
            else when (source) {
                Source.WECHAT -> "(?:微信支付单号|交易单号)"
                Source.ALIPAY -> "(?:支付宝交易号|交易号|交易单号)"
                Source.BANK -> "(?:银行流水号|银行交易流水号)"
                Source.MANUAL -> return null
            }
        // Match field labels at line starts so “原交易单号” cannot become this refund's own id.
        val raw = Regex("(?:^|\\n)$label\\s*[:：]?\\s*([A-Za-z0-9_-]{6,80})(?=$|\\s)").find(body)?.groupValues?.get(1) ?: return null
        return digest(if (portable) raw.trim() else "${source.name}:$raw")
    }

    /** Detect a plausible payment result we could not parse, without persisting any text. */
    fun unknownNotification(packageName: String, title: String, text: String): Boolean {
        if (parseNotification(packageName, title, text, 1, "probe") != null) return false
        if (irrelevant.containsMatchIn(text) || incomplete.containsMatchIn(text)) return false
        val trusted = trusted(packageName,title)
        return trusted && (text.isBlank() || Regex("支付|付款|收款|消费|支出|扣款|退款|到账|入账|转账").containsMatchIn(text))
    }
    fun unknownScreen(packageName: String, texts: List<String>): Boolean {
        if (packageName !in wallets) return false
        return texts.any { it.trim() in setOf("支付成功", "付款成功", "交易成功", "退款成功", "退款到账", "收款成功", "转账成功", "还款成功") }
    }

    internal fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
