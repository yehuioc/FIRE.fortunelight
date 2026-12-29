package local.fortunelight.mobile

import android.content.Context
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Local operational evidence only. No screen, notification, account or contact text is retained. */
object CaptureHealth {
    @Volatile var accessibilityConnected = false
    @Volatile var notificationConnected = false
    private fun prefs(context: Context) = context.getSharedPreferences("capture_health", Context.MODE_PRIVATE)
    fun accessibilityGranted(context: Context) = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?.split(':')?.any { it.startsWith("${context.packageName}/") } == true
    fun listenerGranted(context: Context) = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        ?.split(':')?.any { it.startsWith("${context.packageName}/") } == true
    fun reconnect(context: Context) {
        if (!AppSettings(context).enabled || notificationConnected || !listenerGranted(context)) return
        runCatching {
            android.service.notification.NotificationListenerService.requestRebind(
                android.content.ComponentName(context, PaymentNotificationService::class.java))
        }
    }
    fun signal(context: Context, channel: String) {
        val now = System.currentTimeMillis()
        if (now - lastSignal(context,channel) !in 0L..14999L)
            prefs(context).edit().putLong("signal_$channel",now).apply()
    }
    fun lastSignal(context: Context, channel: String) = prefs(context).getLong("signal_$channel",0L)
    fun refresh(context: Context) {
        context.sendBroadcast(android.content.Intent(SyncJobService.ACTION_UPDATED).setPackage(context.packageName))
    }
    fun captured(context: Context) {
        prefs(context).edit().putLong("last_capture", System.currentTimeMillis()).apply()
        runCatching { SyncScheduler.afterCapture(context) }
    }
    fun lastCapture(context: Context) = prefs(context).getLong("last_capture", 0)
    private fun today() = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString()
    fun unknownCount(context: Context) = if (prefs(context).getString("unknown_day", "") == today()) prefs(context).getInt("unknown_count", 0) else 0
    @Synchronized fun unknown(context: Context, eventKey: String) {
        val p = prefs(context)
        val key = CaptureRules.digest(eventKey)
        if (p.getString("unknown_day", "") == today() && p.getStringSet("unknown_seen", emptySet())?.contains(key) == true) return
        val seen = if (p.getString("unknown_day", "") == today()) p.getStringSet("unknown_seen", emptySet()).orEmpty().toMutableSet() else mutableSetOf()
        seen.add(key)
        p.edit().putString("unknown_day", today()).putInt("unknown_count", unknownCount(context) + 1)
            .putStringSet("unknown_seen", seen.takeLastBounded(200)).commit()
        Notices.health(context, "unknown_format", "有支付相关通知无法识别或内容被隐藏，请核对当天账目并按需补记。")
    }
    private fun Set<String>.takeLastBounded(size: Int) = toList().takeLast(size).toSet()
    private fun checkedDay(context: Context) = prefs(context).getString("checked_day", "") == today()
    fun checkedToday(context: Context) = checkedDay(context) &&
        prefs(context).getInt("checked_unknown",0) >= unknownCount(context) &&
        prefs(context).getLong("checked_at",0) >= lastCapture(context)
    fun markChecked(context: Context) { prefs(context).edit().putString("checked_day", today()).putLong("checked_at",System.currentTimeMillis()).putInt("checked_unknown", unknownCount(context)).commit(); check(context) }
    fun notificationReplies(context: Context) = if (prefs(context).getString("reply_day", "") == today()) prefs(context).getInt("reply_count", 0) else 0
    @Synchronized fun recordNotificationReply(context: Context) { prefs(context).edit().putString("reply_day", today()).putInt("reply_count", notificationReplies(context) + 1).commit() }
    fun recordSyncFailure(context: Context) { val p = prefs(context); if (p.getLong("sync_failure_since", 0) == 0L) p.edit().putLong("sync_failure_since", System.currentTimeMillis()).commit() }
    fun syncRecovered(context: Context) { prefs(context).edit().remove("sync_failure_since").commit() }
    fun issues(context: Context): List<String> {
        val settings = AppSettings(context)
        val issues = mutableListOf<String>()
        if (settings.enabled) {
            val wallet = settings.sourceEnabled(Source.WECHAT) || settings.sourceEnabled(Source.ALIPAY)
            val any = wallet || settings.sourceEnabled(Source.BANK)
            if (!any) issues.add("采集已开启，但还没有允许任何来源")
            if (wallet && !accessibilityGranted(context)) issues.add("支付结果页采集权限未开启或已撤销")
            else if (wallet && !accessibilityConnected) issues.add("支付结果页采集服务尚未连接或已中断")
            if (any && !listenerGranted(context)) issues.add("支付与银行通知访问未开启或已撤销")
            else if (any && !notificationConnected) issues.add("支付通知采集服务尚未连接或已中断")
        }
        if (settings.reminderEnabled && !Notices.allowed(context)) issues.add("每日提醒通知不可显示，请检查通知权限与渠道")
        if (settings.reminderEnabled && !ReminderScheduler.exactAllowed(context)) issues.add("精确提醒未授权，每日提醒可能延迟")
        val checkedUnknown = if (checkedDay(context)) prefs(context).getInt("checked_unknown", 0) else 0
        if (unknownCount(context) > checkedUnknown) issues.add("今天有未识别支付格式或隐藏通知内容，完整性待核对")
        if (prefs(context).getLong("sync_failure_since", 0).let { it > 0 && System.currentTimeMillis() - it >= 60 * 60 * 1000 })
            issues.add("与 Windows 同步已中断超过一小时，手机账目仍保留")
        return issues
    }
    fun check(context: Context) {
        val issues = issues(context)
        if (issues.isEmpty()) Notices.clearHealth(context)
        else Notices.health(context, CaptureRules.digest(issues.joinToString("|")), issues.joinToString("；"))
    }
    fun payload(context: Context, entries: List<LedgerEntry>): JSONObject {
        val p = prefs(context)
        val device = p.getString("device", null) ?: UUID.randomUUID().toString().also { p.edit().putString("device", it).commit() }
        val settings = AppSettings(context)
        fun time(value: Long): Any = if (value > 0) value else JSONObject.NULL
        return JSONObject().put("device_id", device).put("observed_at", System.currentTimeMillis())
            .put("capture_enabled", settings.enabled)
            .put("sources", JSONArray(listOf(Source.WECHAT, Source.ALIPAY, Source.BANK).filter { settings.sourceEnabled(it) }.map { it.name.lowercase() }))
            .put("accessibility_granted", accessibilityGranted(context)).put("accessibility_connected", accessibilityConnected)
            .put("notification_granted", listenerGranted(context)).put("notification_connected", notificationConnected)
            .put("notifications_allowed", Notices.allowed(context)).put("exact_alarm_allowed", ReminderScheduler.exactAllowed(context))
            .put("last_capture_at", time(lastCapture(context))).put("unknown_format_count", unknownCount(context))
            .put("pending_sync_count", entries.count { it.state == LedgerState.READY })
            .put("review_count", entries.count { it.state in setOf(LedgerState.REVIEW, LedgerState.ERROR) })
            .put("last_sync_at", time(settings.lastSync)).put("manual_seconds_today", ManualEffort.seconds(context))
            .put("checked_today", checkedToday(context)).put("notification_replies_today", notificationReplies(context))
            .put("reminder_enabled", settings.reminderEnabled)
            .put("light_feedback", settings.lightMode != LightMode.OFF && settings.lightBasisEnabled)
    }
    fun summaries(context: Context): JSONArray = runCatching { JSONArray(prefs(context).getString("summaries", "[]")) }.getOrDefault(JSONArray())
    @Synchronized fun acceptSummaries(context: Context, response: JSONObject, pairing: Pairing? = null) {
        val settings = AppSettings(context)
        synchronized(FreedomBasis) {
            if (pairing != null && settings.pairing() != pairing) return
            if (settings.lightBasisEnabled && settings.lightMode != LightMode.OFF) FreedomBasis.update(context, response)
        val incoming = response.optJSONArray("summaries") ?: return
        val current = summaries(context)
        val positions = (0 until current.length()).associateBy { current.optJSONObject(it)?.optString("id") }.toMutableMap()
        var added = false
        for (i in 0 until incoming.length().coerceAtMost(12)) {
            val item = incoming.optJSONObject(i) ?: continue
            val id = item.optString("id").take(160)
            if (id.isBlank()) continue
            val clean = JSONObject().put("id", id).put("title", item.optString("title").take(120)).put("body", item.optString("body").take(5000))
            val position = positions[id]
            if (position != null) current.put(position, clean)
            else { positions[id] = current.length(); current.put(clean); added = true }
        }
        val kept = JSONArray()
        for (i in (current.length() - 12).coerceAtLeast(0) until current.length()) kept.put(current.getJSONObject(i))
        prefs(context).edit().putString("summaries", kept.toString()).commit()
        if (added) Notices.summary(context)
        }
    }
}

/** Foreground handling time; gaps after 60 seconds without interaction are excluded. */
object ManualEffort {
    private fun prefs(context: Context) = context.getSharedPreferences("manual_effort", Context.MODE_PRIVATE)
    private fun today() = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString()
    @Synchronized fun add(context: Context, millis: Long) {
        val p = prefs(context)
        val previous = if (p.getString("day", "") == today()) p.getLong("millis", 0) else 0
        p.edit().putString("day", today()).putLong("millis", (previous + millis.coerceIn(0, 60_000)).coerceAtMost(86_400_000)).commit()
    }
    fun seconds(context: Context): Long { val p = prefs(context); return if (p.getString("day", "") == today()) p.getLong("millis", 0) / 1000 else 0 }
}
