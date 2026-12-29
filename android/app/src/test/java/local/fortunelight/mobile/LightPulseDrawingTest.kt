package local.fortunelight.mobile

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import java.io.File
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w420dp-h880dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LightPulseDrawingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val ui get() = shadowOf(Looper.getMainLooper())
    private val report = File(System.getProperty("fortune.projectDir"), "app/build/reports/light-frames/grid-v13")
    private val gold = Color.rgb(255, 209, 102)
    private val dark = Color.rgb(42, 42, 58)
    private val ember = Color.rgb(255, 94, 58)

    private fun children(root: View): List<View> = listOf(root) + if (root is ViewGroup)
        (0 until root.childCount).flatMap { children(root.getChildAt(it)) } else emptyList()

    // Physical coordinates in a fixed mdpi fixture, independent of animation bookkeeping.
    private fun sample(frame: Bitmap, index: Int, dx: Int = 0, dy: Int = 0): Int {
        val compact = frame.height == 320
        val step = if (compact) 358f / 18 else 388f / 18
        val top = if (compact) 185 - 4 * step else 468 - 12 * step
        return frame.getPixel(((if (compact) 31 else 16) + (index % 18 + .5f) * step).toInt() + dx,
            (top + (index / 18 + .5f) * step).toInt() + dy)
    }

    // Nearby sparks and halos tint the edge. Check the majority of the square, not one ray.
    private fun assertNeighbor(frame: Bitmap, index: Int, lit: Boolean) {
        var matching = 0
        for (x in -5..5 step 2) for (y in -5..5 step 2) {
            val c = sample(frame, index, x, y)
            if (if (lit) Color.red(c) >= 235 && Color.green(c) >= 165
                else Color.red(c) < 95 && Color.green(c) < 85) matching++
        }
        assertTrue("neighbor $index lit=$lit matching=$matching/36", matching >= 24)
    }

    private fun frame(view: LightPulseView): Bitmap {
        val height = if (view.mode == LightMode.CENTER) 320 else 880
        view.layout(0, 0, 420, height)
        val result = Bitmap.createBitmap(420, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(result))
        return result
    }

    // Seed a real local balance exactly ten days above the tested payment's result.
    private fun seed(tail: Int, cost: Int) {
        LedgerStore(context).use { store ->
            val day = java.time.LocalDate.now(Mirror.zone).toString()
            val rows = org.json.JSONArray().put(org.json.JSONArray().put(day).put(tail*cost).put("收入").put(false))
            Mirror.accept(store.writableDatabase, org.json.JSONObject().put("rows",rows).put("revision","test")
                .put("as_of",day).put("registered",org.json.JSONArray()).put("past",0).put("show_past",false)
                .put("future",2000).put("assets",0).put("manual",cost).put("override",0))
        }
    }

    @Test fun savedPaymentAndPreviewHaveTheSameSequentialGridInBothModes() {
        context.deleteDatabase("capture-outbox.db")
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        for (mode in listOf(LightMode.CENTER, LightMode.IMMERSIVE)) {
            AppSettings(context).lightMode = mode
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                val decor = controller.get().window.decorView
                val tail = if (mode == LightMode.CENTER) 77 else 221
                seed(tail + mode.ordinal*10,123) // B payment remains pending when C starts.
                val out = File(report, mode.name.lowercase()).apply { mkdirs() }
                LedgerStore(context).use { store ->
                    val item = Observation(Source.WECHAT, System.currentTimeMillis(), 1230L, "测试消费",
                        Kind.EXPENSE, true, mode.name, "receipt-" + mode.name)
                    assertTrue(store.record(item))
                    assertFalse(store.record(item))
                }
                ui.idle()
                val start = SystemClock.uptimeMillis()
                val visited = linkedSetOf<Int>()
                val view = children(decor).filterIsInstance<LightPulseView>().single()
                assertEquals(mode, view.mode)
                // 25 fps from the actual committed-record callback, using the local mirror.
                for (number in 0..44) {
                    val remaining = start + number * 40L - SystemClock.uptimeMillis()
                    if (remaining > 0) ui.idleFor(Duration.ofMillis(remaining))
                    val bmp = frame(view)
                    File(out, "frame$number.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    if (number == 5) {
                        assertEquals(gold, sample(bmp, tail - 12, 5, 5))
                        assertEquals(gold, sample(bmp, tail - 12, -5, -5))
                        assertNotEquals(gold, sample(bmp, tail - 12, 10, 0))
                        assertEquals(dark, sample(bmp, tail + 6))
                        if (mode == LightMode.CENTER) assertEquals(0, Color.alpha(bmp.getPixel(8,8)))
                        else assertTrue(Color.alpha(bmp.getPixel(8,8)) > 120)
                    }
                    if (number in 5..30) {
                        // Check the leading edge. A previous cell can still have an ember or a spark.
                        val newlyDark = (tail-10 until tail).filter { idx ->
                            idx !in visited && (-4..4 step 2).sumOf { x ->
                                (-4..4 step 2).count { y -> Color.green(sample(bmp, idx, x, y)) < 135 }
                            } >= 20
                        }
                        assertTrue("simultaneous changes at frame $number: $newlyDark", newlyDark.size <= 1)
                        for (index in newlyDark) {
                            assertTrue("missing orange flash", Color.red(sample(bmp, index)) > 155)
                            visited.add(index)
                            assertNeighbor(bmp, index - 1, true)
                        }
                    }
                    if (number == 38) {
                        for (index in tail-10 until tail) assertEquals(dark, sample(bmp, index))
                        assertEquals(gold, sample(bmp, tail-11))
                    }
                    bmp.recycle()
                }
                assertEquals((tail-1 downTo tail-10).toList(), visited.toList())
                ui.idleFor(Duration.ofMillis(50))
                assertTrue(children(decor).none { it is LightPulseView })
                children(decor).filterIsInstance<Button>().first { it.text.toString() == "设置" }.performClick()
                children(decor).filterIsInstance<Button>().first { it.text.toString() == "预览熄灭" }.performClick()
                ui.idleFor(Duration.ofMillis(620))
                val preview = frame(children(decor).filterIsInstance<LightPulseView>().single())
                assertTrue(Color.red(sample(preview, tail - 5)) > 180 && Color.green(sample(preview, tail - 5)) < 120)
                preview.recycle()
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun alipayPromoAndBankAlertFromNotificationServiceYieldOneSpend() {
        context.deleteDatabase("capture-outbox.db")
        val listener = Robolectric.buildService(PaymentNotificationService::class.java).create()
        AppSettings(context).apply {
            enabled = true
            setSourceEnabled(Source.ALIPAY,true)
            setSourceEnabled(Source.BANK,true)
        }
        val now = System.currentTimeMillis()
        fun post(pkg: String, title: String, body: String) {
            val notification = android.app.Notification.Builder(context,"payments")
                .setContentTitle(title).setContentText(body).setWhen(now).build()
            listener.get().onNotificationPosted(android.service.notification.StatusBarNotification(
                pkg,pkg,1,null,1234,123,0,notification,android.os.Process.myUserHandle(),now))
        }
        try {
            post("com.android.mms","工商银行","尾号0000卡03月05日12:34支出(消费支付宝-测试商户)321.45元，余额399.00元。")
            post("com.eg.android.AlipayGphone","交易提醒","你有一笔321.45元的支出，领最高1.8元满5元提现。")
            LedgerStore(context).use {
                it.settle(now,automaticOnly=true)
                val payment = it.pendingSync().single()
                assertEquals(32145L,payment.amountCents)
                assertEquals(Source.ALIPAY,payment.source)
                assertEquals(1,it.list().count { row -> row.state == LedgerState.FUNDING })
            }
        } finally { listener.destroy() }
    }

    @Test fun shortWeChatReceiptReachesLedgerAndLampOnceAndTraceContainsNoRawText() {
        context.deleteDatabase("capture-outbox.db")
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val listener = Robolectric.buildService(PaymentNotificationService::class.java).create()
        AppSettings(context).apply {
            enabled = true
            setSourceEnabled(Source.WECHAT, true)
            lightMode = LightMode.CENTER
        }
        val manager = Shadow.extract<ShadowWindowManagerImpl>(context.getSystemService(WindowManager::class.java))
        val host = AccessibilityLightWindow(context)
        PhoneLight.connect(host)
        val now = System.currentTimeMillis()
        fun post(id: Int, text: String, big: String? = null, title: String = "微信支付") {
            val n = android.app.Notification.Builder(context,"payments")
                .setContentTitle(title).setWhen(now).setContentText(text).build()
            if (big != null) n.extras.putCharSequence(android.app.Notification.EXTRA_BIG_TEXT,big)
            listener.get().onNotificationPosted(android.service.notification.StatusBarNotification(
                "com.tencent.mm","com.tencent.mm",id,null,1234,123,0,n,android.os.Process.myUserHandle(),now))
        }
        try {
            CaptureTrace.clear(context)
            post(0,"测试","普通聊天")
            assertTrue(CaptureTrace.report(context).isEmpty())
            CaptureTrace.start(context)
            seed(77,123)
            post(1,"已支付¥12.00")
            post(1,"已支付¥12.00")
            post(2,"已支付¥67.00","已支付¥68.00")
            post(3,"验证码987654，请勿泄露")
            post(4,"支付给隐私商户123456789",title="张三")
            post(5,"已支付¥51.00",title="张三")
            ui.idleFor(Duration.ofMillis(220))
            LedgerStore(context).use {
                val item = it.list().single()
                assertEquals(1200L,item.amountCents)
                assertEquals(Kind.EXPENSE,item.kind)
                it.settle(now,automaticOnly=true)
                assertEquals(item.id,it.pendingSync().single().id)
            }
            assertTrue(manager.views.any { it is LightPulseView })
            val trace = CaptureTrace.report(context)
            assertTrue(trace,trace.contains("已支付 ¥ #.##"))
            assertTrue(trace.contains("字段冲突"))
            assertTrue(trace.contains("未新增"))
            assertTrue(trace.contains("灯阵 · 已请求播放"))
            for (privateText in listOf("张三","隐私商户","123456789","12.00","987654")) assertFalse(trace.contains(privateText))
            CaptureTrace.clear(context)
            assertTrue(CaptureTrace.report(context).isEmpty())
        } finally {
            PhoneLight.disconnect(host)
            host.clear()
            listener.destroy()
        }
    }

    @Test fun savedWithoutForegroundActivityUsesTheServiceWindowAndRemovesIt() {
        context.deleteDatabase("capture-outbox.db")
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val listener = Robolectric.buildService(PaymentNotificationService::class.java).create()
        AppSettings(context).apply {
            enabled = true
            setSourceEnabled(Source.WECHAT, true)
        }
        val manager = Shadow.extract<ShadowWindowManagerImpl>(context.getSystemService(WindowManager::class.java))
        val host = AccessibilityLightWindow(context)
        PhoneLight.connect(host)
        try {
            for (mode in listOf(LightMode.CENTER, LightMode.IMMERSIVE)) {
                AppSettings(context).lightMode = mode
                val now = System.currentTimeMillis()
                seed((if (mode == LightMode.CENTER) 77 else 221) + mode.ordinal*10, 123)
                val notification = android.app.Notification.Builder(context, "payments")
                    .setContentTitle("微信支付").setWhen(now)
                    .setContentText("支付成功￥12.30\n交易单号：AbCd123456" + mode.ordinal + "\n商户：测试午餐").build()
                val posted = android.service.notification.StatusBarNotification("com.tencent.mm", "com.tencent.mm",
                    mode.ordinal, null, 1234, 123, 0, notification, android.os.Process.myUserHandle(), now)
                listener.get().onNotificationPosted(posted)
                LedgerStore(context).use { assertEquals(mode.ordinal + 1, it.list().size) }
                ui.idleFor(Duration.ofMillis(220))
                assertTrue("window missing: " + manager.views, manager.views.any { it is LightPulseView })
                val view = manager.views.filterIsInstance<LightPulseView>().single()
                assertEquals(mode, view.mode)
                val params = view.layoutParams as WindowManager.LayoutParams
                assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params.type)
                assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
                val bmp = frame(view)
                val first = sample(bmp, if (mode == LightMode.CENTER) 76 else 220)
                assertTrue(Color.red(first) > 180 && Color.green(first) < 120)
                bmp.recycle()
                ui.idleFor(Duration.ofMillis(1600))
                assertTrue(manager.views.none { it is LightPulseView })
            }
        } finally {
            PhoneLight.disconnect(host)
            listener.destroy()
        }
    }

    @Test fun estimateCrossesExactlyThePaidCellsAndFractionLeavesNoFalseHole() {
        val view = LightPulseView(context, LightMode.CENTER) {}
        val update = view.play(LightPulse(false))
        update(LightEstimate(-264.0, 110, 99, 10, 9))
        // 110 -> 99, first row of this window begins at day index 18.
        for (i in 0..10) {
            ui.idleFor(Duration.ofMillis(if (i == 0) 200 else 90))
            val bmp = frame(view)
            assertEquals("order $i", ember, sample(bmp, 109 - 18 - i))
            bmp.recycle()
        }
        ui.idleFor(Duration.ofMillis(420))
        val end = frame(view)
        assertEquals(gold, sample(end, 98 - 18))
        assertEquals(dark, sample(end, 99 - 18))
        end.recycle()
        view.play(LightPulse(false, LightEstimate(-6.0, 110, 110, 10, 10)))
        ui.idleFor(Duration.ofMillis(1520))
        val partial = frame(view)
        assertEquals(gold, sample(partial, 109 - 36))
        assertEquals(dark, sample(partial, 110 - 36))
        partial.recycle()
        view.finish()
    }

    @Test fun incomeAdvancesOneSquareAtATime() {
        for (mode in listOf(LightMode.CENTER, LightMode.IMMERSIVE)) {
            val view = LightPulseView(context, mode) {}
            view.play(LightPulse(true))
            val tail = if (mode == LightMode.CENTER) 77 else 221
            for (i in 0..9) {
                ui.idleFor(Duration.ofMillis(if (i == 0) 200 else 86))
                val bmp = frame(view)
                assertEquals(Color.rgb(255,250,225), sample(bmp, tail - 10 + i))
                assertNeighbor(bmp, tail - 9 + i, false)
                bmp.recycle()
            }
            view.finish()
        }
    }
}
