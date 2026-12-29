package local.fortunelight.mobile

import android.app.Notification
import android.os.Bundle

/** Distinct representations of one notification. Never join two monetary texts. */
internal data class NoticeFields(
    val title: String, val fields: Map<String,String>, val messages: List<Pair<Long,String>>,
    val lines: List<String>, val overflow: Boolean
) {
    data class Decision(val item: Observation?, val reason: String, val unknown: Boolean = false, val basis: String = "")

    companion object {
        private val metadata = setOf("副标题","摘要","附加","大标题","标题")
        private val evidence = Regex("支付|付款|消费|支出|扣款|收入|交易|退款|收款|入账|到账|动账|金额")
        @Suppress("DEPRECATION")
        fun read(n: Notification): NoticeFields {
            val extras = n.extras
            var overflow = false
            fun clean(value: CharSequence?): String {
                if (value == null) return ""
                if (value.length > 4000) overflow = true
                return CaptureRules.clean(value.take(4000).toString())
            }
            val fields = linkedMapOf<String,String>()
            fun add(label: String, value: String) { if (value.isNotBlank()) fields[label] = value }
            val title = clean(extras.getCharSequence(Notification.EXTRA_TITLE))
            val big = clean(extras.getCharSequence(Notification.EXTRA_TITLE_BIG))
            if (title.isNotEmpty() && title != big) add("大标题",big)
            add("展开",clean(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)))
            add("正文",clean(extras.getCharSequence(Notification.EXTRA_TEXT)))
            add("副标题",clean(extras.getCharSequence(Notification.EXTRA_SUB_TEXT)))
            add("摘要",clean(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)))
            add("附加",clean(extras.getCharSequence(Notification.EXTRA_INFO_TEXT)))
            val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty()
            val raw = extras.getParcelableArray(Notification.EXTRA_MESSAGES).orEmpty()
            if (lines.size > 25 || raw.size > 25) overflow = true
            val rows = lines.takeLast(25).map { clean(it) }
            rows.forEachIndexed { i,v -> add("单行${i+1}",v) }
            val messages = raw.takeLast(25).map {
                val item = it as? Bundle
                (item?.getLong("time") ?: 0L) to clean(item?.getCharSequence("text"))
            }
            messages.singleOrNull()?.let { add("消息",it.second) }
            return NoticeFields(title.ifEmpty { big },fields,messages,rows,overflow)
        }

        fun decide(pkg: String,title: String,fields: Map<String,String>,time: Long,key: String,
                   grouped: Boolean=false, reject: String?=null): Decision {
            if (!CaptureRules.trusted(pkg,title)) return Decision(null,"来源或标题不匹配")
            if (CaptureRules.sensitive(title) || fields.values.any(CaptureRules::sensitive)) return Decision(null,"敏感内容已排除")
            if (reject != null) return Decision(null,reject,fields.values.any { evidence.containsMatchIn(it) })
            val bodies = fields.filterKeys { it !in metadata }.values.distinct()
            val side = fields.filterKeys { it in metadata }.values.distinct()
            val all = (bodies + side).distinct()
            if (all.isEmpty()) return Decision(null,"正文为空或不可见",true)
            if ((CaptureRules.isBankApp(pkg) && CaptureRules.unsafeNotice(title)) || all.any(CaptureRules::unsafeNotice)) return Decision(null,"未完成、营销或汇总信息已排除")
            val matches = all.mapNotNull { body ->
                val match = CaptureRules.parseNotification(pkg,title,body,time,key)
                    ?: CaptureRules.candidate(pkg,title,body,time,key) ?: return@mapNotNull null
                body to if (body !in bodies || grouped) match.copy(reliable=false) else match
            }
            val parsed=matches.map { it.second }
            val amounts = parsed.mapNotNull { it.amountCents }.distinct()
            val kinds = parsed.map { it.kind }.filter { it != Kind.UNKNOWN }.distinct()
            if (amounts.size > 1 || kinds.size > 1 || parsed.mapNotNull { it.evidenceId }.distinct().size > 1)
                return Decision(null,"字段冲突，未入账",true)
            val item = parsed.maxByOrNull { (if (it.reliable) 8 else 0) + (if (it.evidenceId != null) 4 else 0) +
                (if (it.fundingWallet != null) 2 else 0) + (if (it.kind != Kind.UNKNOWN) 1 else 0) }
            if (item != null) {
                val uncertain = parsed.any { it.amountCents == null } || all.any { it.contains("退款") && item.kind != Kind.REFUND }
                val actual = if (uncertain) item.copy(reliable=false) else item
                val status = when {
                    actual.amountCents == null -> "金额有歧义，待核对"
                    grouped -> "分组消息，待核对"
                    !actual.reliable -> "单笔候选，待核对"
                    else -> "已识别"
                }
                val matchedText=matches.first { it.second === item }.first
                val field=fields.filterValues { it==matchedText }.keys.joinToString("、")
                val kind=when(actual.kind) {
                    Kind.EXPENSE -> "支出"
                    Kind.INCOME -> "收入"
                    Kind.TRANSFER -> "转账"
                    Kind.REFUND -> "退款"
                    Kind.UNKNOWN -> "待分类"
                }
                return Decision(actual,status,basis="依据 "+field+" · "+kind)
            }
            val unknown = all.any { evidence.containsMatchIn(it) || CaptureRules.isCut(it) || CaptureRules.unknownNotification(pkg,title,it) }
            return Decision(null,when {
                !unknown -> "无交易特征"
                all.any(CaptureRules::isCut) -> "内容可能截断，未入账"
                else -> "格式未匹配，未入账"
            },unknown)
        }
    }
}
