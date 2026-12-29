package local.fortunelight.mobile

import android.app.AlertDialog
import android.app.Application
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.net.Uri
import android.widget.Button
import android.widget.EditText
import android.view.View
import android.view.ViewGroup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.time.ZonedDateTime
import java.time.ZoneId
import java.time.Instant
import java.time.Duration
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MobileFlowTest {
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    @Test fun attachedCardReceiptCountsOnceAndCanBeSeparatedFromHome() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("capture-outbox.db")
        val now = System.currentTimeMillis()
        LedgerStore(context) {}.use { store ->
            store.record(CaptureRules.parseNotification("com.eg.android.AlipayGphone","交易提醒",
                "你有一笔321.45元的支出，领最高1.8元满5元提现。",now,"a")!!)
            store.record(CaptureRules.parseNotification("com.android.mms","95588",
                "尾号0000卡03月05日12:34支出(消费支付宝-测试商户)321.45元",now,"b")!!)
            store.settle(now)
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val root = controller.get().window.decorView
        fun labels() = views(root).filterIsInstance<android.widget.TextView>()
        try {
            assertTrue(labels().any { it.text.contains("自动采集 1 笔") })
            assertEquals(1,labels().count { it.text.contains("321.45") && it.text.contains("支出") })
            labels().single { it.text.contains("银行卡扣款 · 测试商户") }.performClick()
            val button = ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE)
            assertEquals("拆开核对",button.text.toString())
            button.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(labels().any { it.text=="处理这笔账" })
            LedgerStore(context).use { store ->
                assertEquals(Source.ALIPAY,store.pendingSync().single().source)
                assertEquals(Source.BANK,store.list().single { it.state==LedgerState.REVIEW }.source)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun unifiedHomeSeparatesManualFromCaptureAndDiagnosticsAreOptIn() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("capture-outbox.db")
        CaptureTrace.clear(context)
        val now = System.currentTimeMillis()
        LedgerStore(context).use { it.addManual(now,1000,Kind.EXPENSE,"测试") }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val root = controller.get().window.decorView
        fun buttons() = views(root).filterIsInstance<Button>()
        fun tap(s: String) = buttons().single { it.text.toString()==s }.performClick()
        try {
            assertTrue(views(root).filterIsInstance<android.widget.TextView>().any { it.text.contains("自动采集 0 笔    手动补记 1 笔") })
            assertFalse(buttons().any { it.text=="账本" || it.text.contains("立即与电脑同步") })
            assertEquals(1,buttons().count { it.text=="手动补记一笔" })
            tap("核对今天")
            assertFalse(CaptureHealth.checkedToday(context))
            tap("今天没有遗漏，完成核对")
            assertTrue(CaptureHealth.checkedToday(context))
            tap("设置")
            tap("漏记排查")
            assertFalse(CaptureTrace.active(context))
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(CaptureTrace.active(context))
            tap("诊断中 · 查看处理记录")
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(CaptureTrace.active(context))
            assertEquals("",CaptureTrace.report(context))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun screenSessionsSurviveServiceRestartAndSeparateExitReentry() {
        val prefs = mutableMapOf<String, String?>()
        fun tracker() = ScreenSession({ prefs[it] }, { k, v -> prefs[k] = v })
        val first = tracker().id("wechat:7")
        assertEquals(first, tracker().id("wechat:7"))
        val again = tracker(); again.exit()
        assertNotEquals(first, again.id("wechat:7"))
        assertNotEquals(again.id("wechat:7"), again.id("wechat:8"))
    }
    @Test fun inFlightRequestRejectsLocalEditsWithoutBlockingOtherEntries() {
        assertTrue(InFlightLedger.claim("sending"))
        try {
            var edited = false
            assertFalse(InFlightLedger.edit("sending") { edited = true; true })
            assertFalse(edited)
            assertTrue(InFlightLedger.edit("other") { true })
            assertFalse(InFlightLedger.claim("sending"))
        } finally { InFlightLedger.release("sending") }
        assertTrue(InFlightLedger.edit("sending") { true })
    }
    @Test fun externalPairingLinkAlwaysRequiresVisibleConfirmation() {
        val raw = """{"host":"192.168.1.20","port":8766,"pin":"${"ab".repeat(32)}","token":"${"x".repeat(32)}"}"""
        val code = "fortune1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(code))
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        assertEquals("保存配对", dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertNull(AppSettings(controller.get()).pairing())
        assertNull(controller.get().intent.data)
        dialog.dismiss()
        controller.pause().stop().destroy()
    }
    @Test fun pairingRequiresPrivateLiteralHostAndValidPin() {
        val raw = """{"host":"192.168.1.20","port":8766,"pin":"${"ab".repeat(32)}","token":"${"x".repeat(32)}"}"""
        val pairing = Pairing.fromCode("fortune1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray()))
        assertEquals("192.168.1.20", pairing.host)
        listOf("127.0.0.1", "8.8.8.8", "172.32.1.2", "192.168.01.2", "192.168.1.2/evil", "localhost", "::1", "10.0.0.999").forEach { assertFalse(it, Pairing.privateHost(it)) }
        listOf("10.0.0.2", "172.16.0.1", "172.31.255.254", "192.168.9.8").forEach { assertTrue(it, Pairing.privateHost(it)) }
        try { Pairing.fromCode("fortune1:" + Base64.getUrlEncoder().encodeToString(raw.replace("192.168.1.20", "8.8.8.8").toByteArray())); fail("public host accepted") } catch (_: IllegalArgumentException) { }
    }
    @Test fun dailyScheduleUsesLocalTimeAndNeverSchedulesPast() {
        val now = ZonedDateTime.parse("2026-11-28T21:31:00+08:00[Asia/Shanghai]")
        assertEquals("2026-11-29T21:30+08:00[Asia/Shanghai]", Instant.ofEpochMilli(ReminderScheduler.nextMillis(21, 30, now)).atZone(ZoneId.of("Asia/Shanghai")).toString())
        val morning = now.withHour(8)
        assertEquals(now.toLocalDate(), Instant.ofEpochMilli(ReminderScheduler.nextMillis(21, 30, morning)).atZone(now.zone).toLocalDate())
        val newYork = ZonedDateTime.parse("2026-03-07T22:00:00-05:00[America/New_York]")
        assertEquals(21, Instant.ofEpochMilli(ReminderScheduler.nextMillis(21, 30, newYork)).atZone(newYork.zone).hour)
    }
    @Test fun wireDateIsShanghaiAndRefundRequiresOriginal() {
        val item = LedgerEntry("sample", Instant.parse("2026-11-27T17:00:00Z").toEpochMilli(), 1230, "测试商户", Source.WECHAT, Kind.EXPENSE, LedgerState.READY)
        val payload = PinnedClient.payload(item)
        assertEquals("2026-11-28", payload.getString("date"))
        assertEquals(1230L, payload.getLong("amount_cents"))
        assertEquals("expense", payload.getString("kind"))
        try { PinnedClient.payload(item.copy(kind = Kind.REFUND)); fail("unlinked refund accepted") } catch (_: IllegalArgumentException) { }
        try { PinnedClient.payload(item.copy(kind = Kind.TRANSFER)); fail("transfer accepted") } catch (_: IllegalArgumentException) { }
    }
    @Test fun manualEntryThroughActualActivityPersistsInOutbox() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("capture-outbox.db")
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val button = views(activity.window.decorView).filterIsInstance<Button>().first { it.text.toString() == "手动补记一笔" }
        button.performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val fields = views(dialog.window!!.decorView).filterIsInstance<EditText>()
        fields[0].setText("12.30"); fields[1].setText("测试午餐")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(LightMode.CENTER, views(activity.window.decorView).filterIsInstance<LightPulseView>().single().mode)
        LedgerStore(context).use { store ->
            val list = store.list()
            assertEquals(1, list.size)
            assertEquals(1230L, list.single().amountCents)
            assertEquals(LedgerState.READY, list.single().state)
            assertEquals(Source.MANUAL, list.single().source)
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1801))
        assertTrue(views(activity.window.decorView).none { it is LightPulseView })
        controller.pause().stop().destroy()
    }
    @Test fun settingsPreviewUsesSelectedModeWithoutSavingAndOffRemovesPreview() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        fun button(label: String) = views(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == label }
        fun select(current: LightMode, next: LightMode) {
            button(current.title).performClick()
            val list = ShadowAlertDialog.getLatestAlertDialog().listView
            list.performItemClick(list.adapter.getView(next.ordinal, null, list), next.ordinal, next.ordinal.toLong())
        }
        button("设置").performClick()
        select(LightMode.CENTER, LightMode.IMMERSIVE)
        button("预览熄灭").performClick()
        assertEquals(LightMode.IMMERSIVE, views(activity.window.decorView).filterIsInstance<LightPulseView>().single().mode)
        LedgerStore(context).use { assertTrue(it.list().isEmpty()) }
        select(LightMode.IMMERSIVE, LightMode.OFF)
        assertEquals(LightMode.OFF, AppSettings(context).lightMode)
        assertTrue(views(activity.window.decorView).none { it is LightPulseView })
        controller.pause().stop().destroy()
    }
    @Test fun oneLocalTextReplyConfirmsExpenseButMultipleCandidatesRequireApp() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("capture-outbox.db")
        Notices.channels(context)
        LedgerStore(context).use { store ->
            store.record(Observation(Source.WECHAT, System.currentTimeMillis(), 2000, "测试店", Kind.TRANSFER, false, "reply-test"))
            store.settle(System.currentTimeMillis())
            val id = store.list().single().id
            fun reply(text: String) {
                val intent = Intent(context, ReviewActionReceiver::class.java).putExtra("id", id)
                val input = RemoteInput.Builder("decision").build()
                RemoteInput.addResultsToIntent(arrayOf(input), intent, Bundle().apply { putCharSequence("decision", text) })
                ReviewActionReceiver().onReceive(context, intent)
            }
            reply("消费")
            assertEquals(Kind.EXPENSE, store.list().single().kind)
            assertEquals(LedgerState.READY, store.list().single().state)
            store.record(Observation(Source.ALIPAY, System.currentTimeMillis(), 2500, "候选甲", Kind.UNKNOWN, false, "reply-multi-1"))
            store.record(Observation(Source.BANK, System.currentTimeMillis(), 3000, "候选乙", Kind.UNKNOWN, false, "reply-multi-2"))
            store.settle(System.currentTimeMillis())
            val second = store.list().first { it.state == LedgerState.REVIEW }
            val intent = Intent(context, ReviewActionReceiver::class.java).putExtra("id", second.id)
            RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder("decision").build()), intent, Bundle().apply { putCharSequence("decision", "消费") })
            ReviewActionReceiver().onReceive(context, intent)
            assertEquals(LedgerState.REVIEW, store.list().first { it.id == second.id }.state)
        }
    }
    @Test fun dailyReminderSettlesOnceAndUsesOneDailyNotification() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("capture-outbox.db")
        Notices.channels(context)
        LedgerStore(context).use { it.record(Observation(Source.WECHAT, System.currentTimeMillis(), 1000, "测试店", Kind.EXPENSE, true, "daily-test")) }
        ReminderScheduler.remindOnce(context)
        ReminderScheduler.remindOnce(context)
        assertEquals(1, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
        LedgerStore(context).use { assertEquals(LedgerState.READY, it.list().single().state) }
    }
}
