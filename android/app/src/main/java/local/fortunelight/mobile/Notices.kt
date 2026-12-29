package local.fortunelight.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

object Notices {
    private const val CHANNEL = "review"
    private const val HEALTH = "health"
    private const val SUMMARY = "summary"
    fun channels(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "每日核对与待确认账目", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "每日一次核对；出现不能确定的账目时邀请确认"; lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(HEALTH, "采集与同步故障", NotificationManager.IMPORTANCE_DEFAULT))
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(SUMMARY, "每周与每月财务摘要", NotificationManager.IMPORTANCE_DEFAULT).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
    }
    fun allowed(context: Context, channel: String = CHANNEL): Boolean = (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() &&
        context.getSystemService(NotificationManager::class.java).getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
    private fun open(context: Context, page: String = "REVIEW") = PendingIntent.getActivity(context, 0,
        Intent(context, MainActivity::class.java).setAction("local.fortunelight.mobile.$page").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun publicNotice(context: Context): Notification = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_light).setContentTitle("今天的钱，确认一下")
        .setContentText("解锁手机后查看账目与核对提醒。")
        .setContentIntent(open(context)).build()
    private fun reason(entry: LedgerEntry) = when {
        entry.amountCents == null -> "金额待核对，请打开应用补全"
        entry.lastError != null -> "同步或交易证据存在冲突，请打开应用核对"
        entry.possibleDuplicateId != null -> "疑似重复，请确认是否独立交易"
        entry.kind == Kind.REFUND -> "退款需要关联原支出，请打开应用"
        entry.kind == Kind.TRANSFER -> "用途不明，请确认消费、收入或转账"
        else -> "交易类型待确认"
    }
    private fun canReply(entry: LedgerEntry) = entry.amountCents != null && entry.kind != Kind.REFUND && entry.lastError == null
    fun lockedDaily(context: Context): Boolean {
        if (!allowed(context)) return false
        context.getSystemService(NotificationManager::class.java).notify(501, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_light).setContentTitle("今天的钱，确认一下")
            .setContentText("解锁手机后打开应用核对账目。")
            .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(open(context)).setAutoCancel(true).build())
        return true
    }
    fun daily(context: Context): Boolean {
        if (!allowed(context)) return false
        val list = LedgerStore(context).use { it.list() }
        val count = list.count { it.state in setOf(LedgerState.REVIEW, LedgerState.ERROR) }
        val candidate = list.firstOrNull { it.state in setOf(LedgerState.REVIEW, LedgerState.ERROR) }
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
        val captured = list.count { it.source != Source.MANUAL && it.state != LedgerState.FUNDING && it.state != LedgerState.IGNORED && java.time.Instant.ofEpochMilli(it.occurredAt).atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate() == today }
        val body = "今天自动采集 $captured 笔。" + if (count == 1 && candidate != null) "${summary(candidate)}；${reason(candidate)}。"
            else if (count > 0) "有 $count 笔需要你确认。点此打开，或补记今天遗漏的收支。" else "点开查看今日记录，有漏记就补一笔。"
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(local.fortunelight.mobile.R.drawable.ic_light).setContentTitle("今天的钱，确认一下")
            .setContentText(body).setStyle(Notification.BigTextStyle().bigText(body)).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotice(context))
            .setContentIntent(open(context)).setAutoCancel(true)
        if (count == 1 && candidate != null && canReply(candidate)) builder.addAction(replyAction(context, candidate))
        context.getSystemService(NotificationManager::class.java).notify(501, builder.build())
        return true
    }
    private fun summary(entry: LedgerEntry): String = "${entry.merchant} · ${entry.amountCents?.let { java.math.BigDecimal.valueOf(it, 2).toPlainString() + "元" } ?: "金额待核对"}"
    private fun replyAction(context: Context, entry: LedgerEntry): Notification.Action {
        val reply = Intent(context, ReviewActionReceiver::class.java).putExtra("id", entry.id)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val builder = Notification.Action.Builder(null, "回复：消费 / 转账 / 重复", PendingIntent.getBroadcast(context, entry.id.hashCode(), reply, flags))
            .addRemoteInput(RemoteInput.Builder("decision").setLabel("消费、收入、转账、重复或忽略；退款请打开应用").build())
        if (Build.VERSION.SDK_INT >= 31) builder.setAuthenticationRequired(true)
        return builder.build()
    }
    fun review(context: Context) {
        if (!allowed(context)) return
        val waiting = LedgerStore(context).use { it.list() }.filter { it.state in setOf(LedgerState.REVIEW, LedgerState.ERROR) }
        val next = waiting.firstOrNull() ?: return
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_light).setContentTitle("有一笔账需要确认")
            .setContentText("${summary(next)}；${reason(next)}。")
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open(context)).setAutoCancel(true)
            .setPublicVersion(publicNotice(context))
        if (waiting.size == 1 && canReply(next)) builder.addAction(replyAction(context, next))
        else builder.setContentTitle("有 ${waiting.size} 笔账需要确认").setContentText("点开同一条通知，在应用内逐笔核对。")
        context.getSystemService(NotificationManager::class.java).notify(502, builder.build())
    }
    fun health(context: Context, key: String, message: String) {
        if (!allowed(context, HEALTH)) return
        val prefs = context.getSharedPreferences("health_alerts", Context.MODE_PRIVATE)
        val today = java.time.LocalDate.now().toString()
        if (prefs.getString("key", "") == key && prefs.getString("day", "") == today) return
        context.getSystemService(NotificationManager::class.java).notify(503, Notification.Builder(context, HEALTH)
            .setSmallIcon(R.drawable.ic_light).setContentTitle("记账采集需要检查")
            .setContentText(message).setStyle(Notification.BigTextStyle().bigText(message))
            .setContentIntent(open(context,"HEALTH")).setAutoCancel(true).build())
        prefs.edit().putString("key", key).putString("day", today).commit()
    }
    fun clearHealth(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(503)
        context.getSharedPreferences("health_alerts", Context.MODE_PRIVATE).edit().clear().apply()
    }
    fun summary(context: Context) {
        if (!allowed(context, SUMMARY)) return
        // Financial figures are only rendered inside the unlocked app, never in a notification.
        context.getSystemService(NotificationManager::class.java).notify(504, Notification.Builder(context, SUMMARY)
            .setSmallIcon(R.drawable.ic_light).setContentTitle("财务摘要已更新")
            .setContentText("解锁并打开指南灯，查看每周或每月的财务摘要。")
            .setContentIntent(open(context,"ANALYSIS")).setAutoCancel(true).build())
    }
}

class ReviewActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val answer = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("decision")?.toString()?.trim() ?: return
        if (context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return
        CaptureHealth.recordNotificationReply(context)
        SyncScheduler.soon(context)
        LedgerStore(context).use { store ->
        // Never overwrite a synced item or accept a stale reply for another notification.
        val entry = store.list().firstOrNull { it.id == id && it.state in setOf(LedgerState.REVIEW, LedgerState.ERROR, LedgerState.OBSERVED) } ?: return
        if (store.list().count { it.state in setOf(LedgerState.REVIEW, LedgerState.ERROR) } > 1) { Notices.review(context); return }
        val changed = InFlightLedger.edit(id) { when (answer) {
            "忽略" -> store.ignore(id)
            "支出", "消费" -> if (entry.amountCents != null) store.review(id, Kind.EXPENSE) else false
            "收入" -> if (entry.amountCents != null) store.review(id, Kind.INCOME) else false
            "转账" -> if (entry.amountCents != null) store.review(id, Kind.TRANSFER) && store.ignore(id) else false
            "重复" -> store.markDuplicate(id)
            else -> false
        } }
        if (changed) {
            context.getSystemService(NotificationManager::class.java).cancel(502)
            context.getSystemService(NotificationManager::class.java).cancel(501)
            SyncScheduler.soon(context)
            Notices.review(context)
        }
        }
    }
}
