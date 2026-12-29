package local.fortunelight.mobile

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.UUID

/** Tracks navigation sessions, not text hashes: two separate equal payments stay separate. */
class ScreenSession(private val read: (String) -> String?, private val write: (String, String?) -> Unit) {
    private var current: String? = read("session")
    private var window: String? = read("window")
    fun exit() {
        if (current == null && window == null) return
        current = null; window = null; write("session", null); write("window", null)
    }
    fun id(windowKey: String): String {
        if (current == null || window != windowKey) {
            current = UUID.randomUUID().toString(); window = windowKey
            write("session", current); write("window", window)
        }
        return "screen:$current"
    }
}

class PaymentAccessibilityService : AccessibilityService() {
    private lateinit var session: ScreenSession
    private val settings by lazy { AppSettings(this) }
    private var lightWindow: AccessibilityLightWindow? = null
    private var foregroundPackage: String? = null
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            PhoneLight.clear()
            session.exit()
        }
    }
    private var lastRead = 0L
    override fun onServiceConnected() {
        super.onServiceConnected()
        CaptureHealth.accessibilityConnected = true
        CaptureTrace.event(this, "结果页服务已连接")
        val prefs = getSharedPreferences("page_session", MODE_PRIVATE)
        val boot = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
        if (prefs.getInt("boot", -2) != boot) prefs.edit().clear().putInt("boot", boot).commit()
        session = ScreenSession({ prefs.getString(it, null) }, { k, v -> prefs.edit().putString(k, v).commit() })
        if (lightWindow == null) {
            lightWindow = AccessibilityLightWindow(this).also(PhoneLight::connect)
            if (android.os.Build.VERSION.SDK_INT >= 33)
                registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
            CaptureHealth.refresh(this)
        }
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::session.isInitialized) return
        CaptureHealth.accessibilityConnected = true
        val packageName = event.packageName?.toString().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && packageName.isNotEmpty()) {
            if (foregroundPackage != null && foregroundPackage != packageName) lightWindow?.clear()
            foregroundPackage = packageName
        }
        val source = when (packageName) { "com.tencent.mm" -> Source.WECHAT; "com.eg.android.AlipayGphone" -> Source.ALIPAY; else -> null }
        if (source == null) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && packageName != "com.android.systemui" && !packageName.contains("inputmethod")) session.exit()
            return
        }
        if (!settings.enabled || !settings.sourceEnabled(source)) { session.exit(); return }
        // Window transitions are never throttled: leaving a result then reentering is a new session.
        val nowElapsed = SystemClock.elapsedRealtime()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && nowElapsed - lastRead < 200) return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) { session.exit(); return }
        lastRead = nowElapsed
        val root = rootInActiveWindow ?: run { CaptureTrace.event(this,"所选应用无可读窗口"); return }
        try {
            if (root.packageName?.toString() != packageName) return
            val texts = mutableListOf<String>()
            collect(root, texts, intArrayOf(0))
            val at = System.currentTimeMillis()
            CaptureHealth.signal(this, "screen")
            val probe = CaptureRules.parseScreen(packageName, texts, at, "probe")
            CaptureTrace.page(this, source, texts, probe != null)
            if (probe == null) {
                if (CaptureRules.unknownScreen(packageName, texts)) CaptureHealth.unknown(this, "screen:$packageName:${CaptureRules.digest(texts.joinToString("|"))}")
                if (texts.isNotEmpty()) session.exit()
                return
            }
            val eventId = session.id("$packageName:${root.windowId}")
            val saved = LedgerStore(this).use { it.record(probe.copy(eventId = eventId)) }
            if (saved) {
                CaptureHealth.captured(this)
                sendBroadcast(Intent(SyncJobService.ACTION_UPDATED).setPackage(this.packageName))
            }
        } finally { @Suppress("DEPRECATION") root.recycle() }
    }
    private fun collect(node: AccessibilityNodeInfo, result: MutableList<String>, visits: IntArray) {
        if (++visits[0] > 300 || result.size >= 150 || node.isPassword || !node.isVisibleToUser) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { result.add(it.take(500)) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() && it != node.text?.toString() }?.let { result.add(it.take(500)) }
        for (i in 0 until node.childCount.coerceAtMost(60)) {
            val child = node.getChild(i) ?: continue
            try { collect(child, result, visits) } finally { @Suppress("DEPRECATION") child.recycle() }
        }
    }
    override fun onInterrupt() { lightWindow?.clear(); CaptureHealth.accessibilityConnected = false; CaptureHealth.check(this) }
    override fun onUnbind(intent: Intent?): Boolean {
        releaseLightWindow()
        return super.onUnbind(intent)
    }
    override fun onDestroy() { releaseLightWindow(); super.onDestroy() }
    private fun releaseLightWindow() {
        lightWindow?.let {
            PhoneLight.disconnect(it)
            unregisterReceiver(screenOff)
            lightWindow = null
        }
        CaptureHealth.accessibilityConnected = false
        CaptureHealth.refresh(this)
        CaptureHealth.check(this)
    }
}

class PaymentNotificationService : NotificationListenerService() {
    private val settings by lazy { AppSettings(this) }
    override fun onListenerConnected() {
        super.onListenerConnected()
        CaptureHealth.notificationConnected = true
        CaptureTrace.event(this,"通知服务已连接")
        CaptureHealth.refresh(this)
    }
    override fun onDestroy() {
        CaptureHealth.notificationConnected = false
        CaptureHealth.refresh(this)
        super.onDestroy()
    }
    override fun onListenerDisconnected() {
        CaptureHealth.notificationConnected = false
        CaptureHealth.refresh(this)
        CaptureHealth.check(this)
        runCatching { requestRebind(android.content.ComponentName(this, PaymentNotificationService::class.java)) }
        CaptureTrace.event(this,"通知服务断开，已请求重连")
        super.onListenerDisconnected()
    }
    // Match the current default SMS handler without reading the SMS database.
    private var defaultSms: String? = null
    private var refreshSms = 0L
    private fun canonical(pkg: String): String? {
        if (CaptureRules.sourceOf(pkg) != null) return pkg
        if (!settings.sourceEnabled(Source.BANK)) return null
        val now = SystemClock.elapsedRealtime()
        if (now >= refreshSms) {
            defaultSms = runCatching { android.provider.Telephony.Sms.getDefaultSmsPackage(this) }.getOrNull()
            refreshSms = now + 60_000
        }
        return "com.android.mms".takeIf { pkg == defaultSms }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || !settings.enabled) return
        val pkg = canonical(sbn.packageName) ?: return
        val source = CaptureRules.sourceOf(pkg) ?: return
        if (!settings.sourceEnabled(source)) return
        CaptureHealth.notificationConnected = true
        CaptureHealth.signal(this, "notice")
        // Never flatten a summary, an inbox or a messaging history into a payment.
        val n = sbn.notification
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
            CaptureTrace.event(this, "通知分组摘要 · 跳过，避免重复")
            return
        }
        val data = runCatching { NoticeFields.read(n) }.getOrNull()
        if (data == null) {
            CaptureTrace.event(this,"通知字段无法读取")
            return
        }
        val title = data.title
        if (!CaptureRules.trusted(pkg,title)) {
            // Do not retain chats or SMS from unknown senders. An unfamiliar Alipay
            // payment heading is useful for diagnosis, never for booking.
            if (source == Source.ALIPAY && CaptureTrace.active(this) &&
                Regex("交易|动账|扣款|消费|收款|付款|账务|支付").containsMatchIn(title) &&
                !CaptureRules.sensitive(title) && data.fields.values.none(CaptureRules::sensitive)) {
                CaptureTrace.notice(this,source,title,data.fields,"未支持的支付标题，未入账",true)
            }
            return
        }
        val created = n.`when`.takeIf { it in (sbn.postTime - 30L * 24 * 60 * 60 * 1000)..(sbn.postTime + 5 * 60 * 1000) } ?: sbn.postTime
        fun handle(at: Long, fields: Map<String,String>, grouped: Boolean = false, reason: String? = null) {
            val key = "notification:${sbn.key}:$at"
            val decision = NoticeFields.decide(pkg,title,fields,at,key,grouped,reason)
            val parsed = decision.item
            if (parsed == null) {
                CaptureTrace.notice(this,source,title,fields,decision.reason,decision.unknown)
                if (decision.unknown) CaptureHealth.unknown(this,key)
                return
            }
            val observation = parsed.copy(eventId="$key:${parsed.evidenceId.orEmpty()}",needsReview=!parsed.reliable)
            val saved = LedgerStore(this).use { it.record(observation) }
            CaptureTrace.notice(this,source,title,fields,if (saved) decision.reason else "相同事件或订单，未新增",false,decision.basis)
            if (saved) {
                CaptureHealth.captured(this)
                sendBroadcast(Intent(SyncJobService.ACTION_UPDATED).setPackage(packageName))
            }
        }
        if (data.overflow) {
            handle(created,data.fields,true,"通知超长，未入账")
            return
        }
        if (data.messages.size > 1) {
            // Only timestamped, fresh messages from the same trusted conversation are candidates.
            val counts = data.messages.groupingBy { it.first }.eachCount()
            for ((i,part) in data.messages.withIndex()) {
                val (time,body) = part
                val fields = mapOf("消息${i+1}" to body)
                if (time == 0L || counts[time] != 1) handle(created,fields,true,"多条消息时间缺失或相同")
                else if (time in sbn.postTime-120_000L..sbn.postTime+5000L) handle(time,fields,true)
            }
            return
        }
        if (data.lines.size > 1) {
            // Without independent times, do not re-import previously shown lines.
            handle(created,data.fields,true,"多行摘要，无法确定单笔时间")
            return
        }
        val messageTime = data.messages.singleOrNull()?.first ?: 0L
        if (messageTime > 0L && messageTime !in sbn.postTime-120_000L..sbn.postTime+5000L) {
            CaptureTrace.event(this,"消息时间与通知相差过大，跳过历史内容")
            return
        }
        handle(if (messageTime>0) messageTime else created,data.fields)
    }
}
