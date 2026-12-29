package local.fortunelight.mobile

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import java.time.ZonedDateTime
import java.time.LocalDate

object ReminderScheduler {
    fun exactAllowed(context: Context): Boolean = Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    fun nextMillis(hour: Int, minute: Int, now: ZonedDateTime = ZonedDateTime.now()): Long {
        var target = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!target.isAfter(now)) target = target.plusDays(1)
        return target.toInstant().toEpochMilli()
    }
    private fun intent(context: Context) = PendingIntent.getBroadcast(context, 401,
        Intent(context, ReminderReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun schedule(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java)
        val pending = intent(context)
        alarm.cancel(pending)
        val settings = AppSettings(context)
        if (!settings.reminderEnabled) return
        val time = nextMillis(settings.reminderHour, settings.reminderMinute)
        try {
            if (exactAllowed(context)) alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pending)
            else alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pending)
        } catch (_: SecurityException) { alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pending) }
    }
    fun catchUp(context: Context) {
        val settings = AppSettings(context)
        val now = ZonedDateTime.now()
        if (settings.reminderEnabled && (now.hour > settings.reminderHour || now.hour == settings.reminderHour && now.minute >= settings.reminderMinute)) {
            remindOnce(context)
        }
    }
    fun remindOnce(context: Context) {
        val settings = AppSettings(context)
        val today = LocalDate.now().toString()
        if (!settings.reminderEnabled) return
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            if (settings.lastReminderAlertDate != today) {
                if (Notices.lockedDaily(context)) settings.lastReminderAlertDate = today
            }
            return
        }
        if (settings.lastReminderDate != today) {
            LedgerStore(context).use { it.settle(System.currentTimeMillis()) }
            settings.lastReminderDate = today
        }
        CaptureHealth.check(context)
        if (settings.lastReminderAlertDate != today && Notices.daily(context)) settings.lastReminderAlertDate = today
        SyncScheduler.soon(context)
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val settings = AppSettings(context)
        if (!settings.reminderEnabled) return
        ReminderScheduler.remindOnce(context)
        ReminderScheduler.schedule(context)
    }
}

class RestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) return
        ReminderScheduler.catchUp(context)
        ReminderScheduler.schedule(context)
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return
        CaptureHealth.reconnect(context)
        SyncScheduler.restore(context)
        SyncScheduler.soon(context)
    }
}
