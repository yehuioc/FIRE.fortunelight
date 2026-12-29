package local.fortunelight.mobile

import android.content.Context
import android.os.Build
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Device-only diagnostic. Redact before persisting, including when the payment parser fails. */
internal object CaptureTrace {
    private const val DAY = 86_400_000L
    private const val CAP = 100
    private const val NOTICES = 300
    private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    private fun prefs(c: Context) = c.getSharedPreferences("capture_trace_15", Context.MODE_PRIVATE)
    // Keep the clause layout, numbers' shape, separators and payment vocabulary. Unknown
    // free text (names, merchant, references, addresses, chat) is represented by its span.
    private val token = Regex("""微信支付凭证|微信支付|支付宝|财付通|工商银行|储蓄卡|信用卡|借记卡|银行卡|支付助手|账单通知|交易提醒|交易通知|消费提醒|动账提醒|动账通知|付款通知|交易详情|交易明细|查看详情|查看账单|查阅|查询|请勿|如果|已完成|待确认|本次交易|部分退款|转入|转出|付款方|收款方|扫码|网购|网银|快捷|借记|贷记|尾款|账户|账户余额|可用余额|可用额度|短信|支取|支用|扣除|减免|扣减|账务|动账|金额为|提醒|人民币|条消息|收款到账通知|收付款|你有一笔|您有一笔|有一笔|的支出|成功支付|成功付款|支付成功|付款成功|交易成功|消费成功|已成功支付|已支付|已付款|使用零钱通支付|使用零钱支付|支付失败|未支付|待支付|支付中|支付方式|扣款成功|实付款|实付|人民币|交易单号|订单号|支付单号|商户名称|到账通知|已退款|退款到账|余额|收款|退款|退回|到账|入账|转账|扣款|已扣|支付|付款|消费|交易|支出|收入|商户|商家|商品|金额|还款|充值|成功|失败|取消|本次|本笔|已向|尾号|卡号|点击查看|点击|点此|前往|查看|更多|明细|账单|详情|领取|领最高|最高|可领|满|提现|优惠|立减|奖励|积分|美元|元|POS|USD|CNY|RMB|[¥￥]|[0-9]+(?:[.,][0-9]+)*|[，。！：；、…（）【】!?.,:;()\-—/]|[ \t]+|\n""")
    internal fun shape(raw: String): String {
        if (raw.isBlank()) return "空"
        if (CaptureRules.sensitive(raw)) return "敏感内容已排除"
        val result = mutableListOf<String>()
        var end = 0
        fun gap(i: Int) { if (i > end) result.add("〈文本×"+(i-end)+"〉") }
        for (m in token.findAll(raw)) {
            gap(m.range.first)
            val v = m.value
            result.add(when {
                v.first().isDigit() -> if ('.' in v) "#."+"#".repeat(v.substringAfterLast('.').length.coerceAtMost(4)) else "#"
                v=="\n" -> "↵"
                v.isBlank() -> "␣"
                else -> v
            })
            end = m.range.last + 1
        }
        gap(raw.length)
        return result.joinToString(" ")
    }

    @Synchronized fun start(c: Context,days: Int=1) {
        require(days==1 || days==7)
        val now=System.currentTimeMillis()
        prefs(c).edit().clear().putLong("until",now+days*DAY).putLong("start",now).putInt("days",days).apply()
        event(c,"已开始 · 仅记录所选支付来源的脱敏结构和处理结果")
    }
    @Synchronized fun clear(c: Context) { prefs(c).edit().clear().apply() }
    fun until(c: Context) = prefs(c).getLong("until",0)
    fun active(c: Context): Boolean {
        val data=prefs(c)
        val duration=data.getInt("days",0)
        // An existing 1.5 session can be read but does not opt into richer diagnostics.
        return (duration==1 || duration==7) && until(c)-System.currentTimeMillis() in 1L..duration*DAY
    }
    private fun whenSaved(ms: Long) = clock.format(Instant.ofEpochMilli(ms))
    @Synchronized fun report(c: Context,issuesOnly: Boolean=false): String {
        val data = prefs(c)
        val end = until(c)
        if (end == 0L) return ""
        if (System.currentTimeMillis() >= end+DAY) { clear(c); return "" }
        val n = data.getInt("n",0)
        val count = data.getInt("count",0)
        val notifications = (count-1 downTo maxOf(count-NOTICES,0)).mapNotNull {
            if (issuesOnly && !data.getBoolean("issue"+it%NOTICES,false)) null
            else data.getString("notice"+it%NOTICES,null)
        }
        if (issuesOnly) return notifications.joinToString("\n\n")
        val events = (n-1 downTo maxOf(n-CAP,0)).mapNotNull { data.getString("r"+it%CAP,null) }
        return (notifications+events).joinToString("\n\n")
    }

    @Synchronized fun summary(c: Context): String {
        val data=prefs(c)
        fun number(key: String)=data.getInt(key,0)
        return "通知及分组明细 "+(number("count")+number("excluded"))+" 条 · 识别 "+number("ok")+" · 候选 "+number("review")+
            " · 未识别 "+number("miss")+" · 重复 "+number("repeat")+" · 过滤 "+number("excluded")+
            "\n已关联扣款 "+number("links")+" 次。以上为处理次数，实际笔数看首页。"
    }
    @Synchronized fun export(c: Context): String {
        val body=report(c)
        if (body.isEmpty()) return ""
        val start=prefs(c).getLong("start",0)
        val version=c.packageManager.getPackageInfo(c.packageName,0).versionName
        val begin=if (start>0) whenSaved(start) else "旧版诊断"
        return "指南灯 $version · Android API "+Build.VERSION.SDK_INT+" · 脱敏诊断\n"+
            "开始 $begin · 截至 "+whenSaved(minOf(until(c),System.currentTimeMillis()))+"\n"+
            "导出时通知服务"+(if (CaptureHealth.notificationConnected) "已连接" else "未连接")+
            " · 页面服务"+(if (CaptureHealth.accessibilityConnected) "已连接" else "未连接")+"\n"+
            summary(c)+"\n# 代替数字，〈文本×长度〉代替自由文本。通知最多 300 条，处理记录最多 100 条，各自按时间倒序。\n\n"+body
    }

    private fun channel(s: Source) = when (s) {
        Source.WECHAT -> "微信"
        Source.ALIPAY -> "支付宝"
        Source.BANK -> "银行"
        Source.MANUAL -> "手动"
    }
    @Synchronized fun event(c: Context, label: String) {
        if (!active(c)) return
        val data = prefs(c)
        val now = System.currentTimeMillis()
        val n = data.getInt("n",0)
        if (data.getString("last",null) == label && now - data.getLong("time",0) in 0..15000L) return
        data.edit().putString("r"+n%CAP,whenSaved(now)+"  "+label)
            .putInt("n",n+1).putString("last",label).putLong("time",now).apply()
    }
    @Synchronized fun linked(c: Context) {
        if (!active(c)) return
        val data=prefs(c)
        data.edit().putInt("links",data.getInt("links",0)+1).apply()
        event(c,"支付与银行卡扣款已关联 · 只记一笔")
    }
    @Synchronized fun notice(c: Context, source: Source, title: String, fields: Map<String,String>, result: String, unknown: Boolean, basis: String="") {
        if (!active(c)) return
        val data=prefs(c)
        val key=when {
            unknown -> "miss"
            result=="已识别" -> "ok"
            "待核对" in result -> "review"
            "未新增" in result -> "repeat"
            else -> "excluded"
        }
        val n=data.getInt("count",0)
        val editor=data.edit().putInt(key,data.getInt(key,0)+1)
        if (key=="excluded") {
            editor.apply()
            return
        }
        val details=fields.entries.joinToString("\n") { (name,body) ->
            val masked=shape(body)
            name+" ("+body.length+" 字)  "+masked.take(1500)+if(masked.length>1500) "〈超长省略〉" else ""
        }
        val row=whenSaved(System.currentTimeMillis())+"  "+channel(source)+"通知 · "+result+
            (if (basis.isBlank()) "" else "\n"+basis)+"\n标题 "+shape(title)+"\n"+details.ifEmpty { "正文为空" }
        editor.putString("notice"+n%NOTICES,if(row.length<=4096) row else row.take(4096)+"〈超长省略〉")
            .putBoolean("issue"+n%NOTICES,unknown || key=="review").putInt("count",n+1).apply()
    }
    fun page(c: Context, source: Source, lines: List<String>, matched: Boolean) {
        if (!active(c)) return
        val text = lines.joinToString(" ")
        if (!matched && !CaptureRules.unknownScreen(if (source==Source.WECHAT) "com.tencent.mm" else "com.eg.android.AlipayGphone",lines) &&
            !("账单详情" in text && "使用零钱" in text)) return
        val reason=when {
            matched -> "识别到结果页"
            "账单详情" in text && "使用零钱" in text -> "历史凭证，防止重记"
            else -> "结果页缺字段或金额"
        }
        // Page diagnostics never store arbitrary node text, even in a payment app.
        event(c,channel(source)+"页面 · "+reason+" · 可读节点 "+lines.size)
    }
}
