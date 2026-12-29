package local.fortunelight.mobile

import android.app.Application
import android.app.NotificationManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class HealthFlowTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun clear() {
        context.deleteDatabase("capture-outbox.db")
        listOf("capture_health", "health_alerts", "manual_effort", "light_settings").forEach {
            context.getSharedPreferences(it, 0).edit().clear().commit()
        }
        CaptureHealth.accessibilityConnected = false
        CaptureHealth.notificationConnected = false
        Notices.channels(context)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }
    @Test fun traceBoundsAndExpiration() {
        CaptureTrace.start(context)
        repeat(120) { CaptureTrace.event(context,"test-$it") }
        val report = CaptureTrace.report(context)
        assertEquals(100,report.split("\n\n").size)
        assertFalse(report.contains("test-19\n"))
        assertTrue(report.contains("test-119"))
        val pref = context.getSharedPreferences("capture_trace_15",0)
        pref.edit().putLong("until",System.currentTimeMillis()-1).commit()
        CaptureTrace.event(context,"late")
        assertFalse(CaptureTrace.active(context))
        assertFalse(CaptureTrace.report(context).contains("late"))
        pref.edit().putLong("until",1).commit()
        assertEquals("",CaptureTrace.report(context))
    }
    @Test fun unknownFormatsAreCountedOncePerDayWithoutRetainingRawText() {
        assertTrue(CaptureRules.unknownNotification("com.tencent.mm", "微信支付", "支付成功，金额已隐藏"))
        assertFalse(CaptureRules.unknownNotification("com.tencent.mm", "朋友", "支付成功，金额已隐藏"))
        assertFalse(CaptureRules.unknownNotification("com.tencent.mm", "微信支付", "验证码123456"))
        CaptureHealth.unknown(context, "synthetic-event")
        CaptureHealth.unknown(context, "synthetic-event")
        assertEquals(1, CaptureHealth.unknownCount(context))
        val p = context.getSharedPreferences("capture_health", 0)
        assertFalse(p.all.toString().contains("synthetic-event"))
        p.edit().putString("unknown_day", LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1).toString()).commit()
        CaptureHealth.unknown(context, "synthetic-event")
        assertEquals(1, CaptureHealth.unknownCount(context))
        assertTrue(CaptureHealth.issues(context).any { it.contains("未识别") })
        CaptureHealth.markChecked(context)
        assertFalse(CaptureHealth.issues(context).any { it.contains("未识别") })
        CaptureHealth.unknown(context, "new-format-event")
        assertTrue(CaptureHealth.issues(context).any { it.contains("未识别") })
    }
    @Test fun heartbeatDistinguishesNoCaptureFromZeroSpendingAndIncludesHumanBurden() {
        ManualEffort.add(context, 12_500)
        CaptureHealth.recordNotificationReply(context)
        CaptureHealth.markChecked(context)
        val payload = CaptureHealth.payload(context, emptyList())
        assertTrue(payload.isNull("last_capture_at"))
        assertTrue(payload.isNull("last_sync_at"))
        assertEquals(12L, payload.getLong("manual_seconds_today"))
        assertEquals(1, payload.getInt("notification_replies_today"))
        assertTrue(payload.getBoolean("checked_today"))
        assertTrue(payload.getBoolean("reminder_enabled"))
        assertEquals(0, payload.getInt("pending_sync_count"))
        assertFalse(payload.has("expense_cents"))
        AppSettings(context).apply { enabled = true; setSourceEnabled(Source.WECHAT, true) }
        assertTrue(CaptureHealth.issues(context).any { it.contains("权限未开启") })
    }
    @Test fun refreshedSummaryReplacesBodyWithoutNotifyingAgainAndNotificationHidesFigures() {
        fun response(body: String) = JSONObject().put("summaries", JSONArray().put(JSONObject().put("id", "weekly-1").put("title", "本周摘要").put("body", body)))
        CaptureHealth.acceptSummaries(context, response("收入12345元"))
        val manager = context.getSystemService(NotificationManager::class.java)
        val notification = manager.activeNotifications.single { it.id == 504 }.notification
        assertFalse(notification.extras.toString().contains("12345"))
        manager.cancel(504)
        CaptureHealth.acceptSummaries(context, response("补齐盘点后更新67890元"))
        assertEquals("补齐盘点后更新67890元", CaptureHealth.summaries(context).getJSONObject(0).getString("body"))
        assertFalse(manager.activeNotifications.any { it.id == 504 })
    }
    @Test fun persistedCaptureProvenanceSurvivesReopenAndLegacyWireShapeStaysUnchanged() {
        val observation = CaptureRules.parseNotification("com.tencent.mm", "微信支付", "支付成功￥12.34\n交易单号：AbCd123456\n商户：测试午餐", System.currentTimeMillis(), "provenance-test")!!
        assertEquals(CaptureRules.digest("AbCd123456"), observation.orderHash)
        LedgerStore(context).use { it.record(observation); it.settle(System.currentTimeMillis()) }
        LedgerStore(context).use { store ->
            val item = store.list().single()
            assertTrue(item.capturedAt > 0)
            assertEquals("passive", PinnedClient.payload(item).getString("capture_mode"))
            assertEquals(observation.orderHash, PinnedClient.payload(item).getString("order_hash"))
            assertTrue(store.review(item.id, Kind.EXPENSE))
            assertEquals("confirmed", PinnedClient.payload(store.list().single()).getString("capture_mode"))
            val manual = store.addManual(System.currentTimeMillis(), 100, Kind.INCOME, "测试手记")
            assertEquals("manual", PinnedClient.payload(store.list().first { it.id == manual }).getString("capture_mode"))
            assertFalse(PinnedClient.payload(item.copy(capturedAt = 0)).has("capture_mode"))
        }
    }
    @Test fun dailyReminderProvidesContextButPublicVersionAndMissingAmountsStaySafe() {
        LedgerStore(context).use { store ->
            store.record(Observation(Source.WECHAT, System.currentTimeMillis(), null, "测试店", Kind.UNKNOWN, false, "missing-amount"))
            store.settle(System.currentTimeMillis())
        }
        Notices.daily(context)
        val notice = context.getSystemService(NotificationManager::class.java).activeNotifications.single { it.id == 501 }.notification
        assertTrue(notice.extras.getCharSequence("android.text").toString().contains("金额待"))
        assertTrue(notice.actions.isNullOrEmpty())
        assertFalse(notice.publicVersion.extras.toString().contains("测试店"))
    }
    @Test fun upgradingLegacyQueuePreservesTheFrozenRequestAndDoesNotInventPassiveEvidence() {
        val file = context.getDatabasePath("capture-outbox.db")
        file.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE entries (id TEXT PRIMARY KEY, occurred_at INTEGER NOT NULL, amount_cents INTEGER, merchant TEXT NOT NULL, source TEXT NOT NULL, kind TEXT NOT NULL, state TEXT NOT NULL, original_id TEXT, possible_duplicate_id TEXT, last_error TEXT, reliable INTEGER NOT NULL, user_confirmed INTEGER NOT NULL DEFAULT 0, evidence_id TEXT, original_evidence_id TEXT)")
            db.execSQL("CREATE TABLE events (event_key TEXT PRIMARY KEY, entry_id TEXT NOT NULL)")
            db.execSQL("CREATE TABLE delivery_inflight (entry_id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO entries (id,occurred_at,amount_cents,merchant,source,kind,state,reliable) VALUES ('legacy',123456789,100,'历史记录','WECHAT','EXPENSE','READY',1)")
            db.execSQL("INSERT INTO delivery_inflight VALUES ('legacy')")
            db.version = 2
        }
        LedgerStore(context).use { store ->
            val frozen = store.beginSync("legacy")!!
            store.readableDatabase.rawQuery("SELECT light_feedback_committed FROM entries WHERE id='legacy'", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
            }
            assertEquals("unknown", frozen.captureMode)
            assertEquals(0, frozen.capturedAt)
            val wire = PinnedClient.payload(frozen)
            assertFalse(wire.has("captured_at"))
            assertFalse(wire.has("capture_mode"))
            assertFalse(wire.has("order_hash"))
            assertFalse(store.review("legacy", Kind.INCOME))
            store.markSynced("legacy", frozen)
            assertEquals(LedgerState.SYNCED, store.list().single().state)
        }
    }
}
