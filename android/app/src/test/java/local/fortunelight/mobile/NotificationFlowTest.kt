package local.fortunelight.mobile

import android.app.*
import android.net.Uri
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.*
import android.widget.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28,35],application=Application::class)
class NotificationFlowTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val ali="com.eg.android.AlipayGphone"
    private val wx="com.tencent.mm"
    private val bank="com.android.mms"
    private val now=System.currentTimeMillis()
    private val listener by lazy { Robolectric.buildService(PaymentNotificationService::class.java).create() }
    private fun post(id: Int, body: String, title: String="交易提醒", pkg: String=ali, customize: (Bundle)->Unit={}) {
        val n=Notification.Builder(app,"test").setWhen(now).setContentTitle(title).setContentText(body).build()
        customize(n.extras)
        listener.get().onNotificationPosted(StatusBarNotification(pkg,pkg,id,null,1234,123,0,n,android.os.Process.myUserHandle(),now))
    }
    @Before fun setup() {
        app.deleteDatabase("capture-outbox.db")
        AppSettings(app).apply {
            enabled=true
            for (s in listOf(Source.WECHAT,Source.ALIPAY,Source.BANK)) setSourceEnabled(s,true)
        }
        CaptureTrace.start(app,7)
    }
    @After fun close() { listener.destroy(); CaptureTrace.clear(app) }

    @Test fun differentLayoutsAreNormalizedAndNeverGuessCents() {
        val variants=listOf("你有一笔321.45元的支出，领取优惠券3元。","你有一笔321.45元的支出，点击查看","你有一笔321.45元的支出，领最高1.8元满5元提现。点击查看",
            "已支付 ¥321.45，点击查看详情","支付成功321.45元","消费人民币321.45元","本次交易支出321.45元",
            "向测试商户付款321.45元","已向测试商户支付￥321.45。账户余额90元","您有一笔 321.45 元的支出。")
        for (body in variants) {
            val e=NoticeFields.decide(ali,"交易提醒",mapOf("正文" to body),now,"a").item
            assertEquals(body,32145L,e?.amountCents)
            assertEquals(body,Kind.EXPENSE,e?.kind)
        }
        for (body in listOf("支付成功￥10.1…","如支付成功，支付金额50元","余额321.45元","你有一笔321.4…","您预约成功","交易金额321.45元，验证码555888",
            "支付失败 321.45元","已支付321.45元，已退款","待付款321.45元","领最高1.8元满5元提现。",
            "还款提醒321.45元","消费金额100元，扣款金额99元","已支付100.00美元","交易金额123.456元","本月消费金额400元")) {
            assertFalse(body,NoticeFields.decide(ali,"交易提醒",mapOf("正文" to body),now,"a").item?.reliable==true)
        }
        post(1,"你有一笔321.4…") { it.putCharSequence(Notification.EXTRA_BIG_TEXT,variants[1]) }
        post(1,"你有一笔321.4…") { it.putCharSequence(Notification.EXTRA_BIG_TEXT,variants[1]) }
        post(2,"已支付￥22.00") { it.putCharSequence(Notification.EXTRA_BIG_TEXT,"已支付￥23.00") }
        post(3,"你有一笔99.9…")
        post(4,"付款100元","普通聊天",wx)
        post(5,"") { it.putCharSequence(Notification.EXTRA_SUB_TEXT,"本次交易金额 31.50元") }
        LedgerStore(app).use { store ->
            store.settle(now,automaticOnly=true)
            assertEquals(32145L,store.pendingSync().single().amountCents)
            val unknown=store.list().single { it.state==LedgerState.REVIEW }
            assertEquals(3150L,unknown.amountCents)
            assertEquals(Kind.UNKNOWN,unknown.kind)
            assertTrue(store.review(unknown.id,Kind.INCOME))
            assertEquals(2,store.pendingSync().size)
        }
        val trace=CaptureTrace.export(app)
        assertTrue(trace,trace.contains("字段冲突") && trace.contains("内容可能截断"))
        assertTrue(trace.contains("依据 展开 · 支出") && trace.contains("正文") && trace.contains("点击查看"))
        assertFalse(trace.contains("普通聊天"))
    }

    @Test fun separateMessageTimesSurviveGroupUpdatesAndOldMessagesStayOut() {
        fun msg(at: Long,body: String)=Bundle().apply { putLong("time",at); putCharSequence("text",body) }
        val collection=arrayOf(msg(now-500000,"已支付¥100.00"),msg(now-3000,"已支付¥4.60"),msg(now,"已支付¥9.10"))
        repeat(2) { post(2,"你有3条消息") { it.putParcelableArray(Notification.EXTRA_MESSAGES,collection) } }
        post(3,"共两笔") { it.putCharSequenceArray(Notification.EXTRA_TEXT_LINES,arrayOf("已支付¥21.00","已支付¥22.00")) }
        LedgerStore(app).use { store ->
            store.settle(now)
            assertEquals(listOf(460L,910L),store.list().mapNotNull { it.amountCents }.sorted())
            assertTrue(store.list().all { it.state==LedgerState.REVIEW })
            assertTrue(store.pendingSync().isEmpty())
        }
        assertTrue(CaptureTrace.report(app,true).contains("多行摘要"))
    }

    @Test fun bankFundingWechatAndPrivacy() {
        post(1,"尾号0899卡03月05日12:34支出(消费财付通-张三)12.00元，余额123.45元。","95588",bank)
        post(2,"已支付¥12.00","微信支付",wx)
        post(3,"您的验证码627199，交易金额6.50元","95588",bank)
        post(4,"已支付¥12.00","李四",wx)
        post(5,"交易金额91.21元，姓名王小明，订单号Abcd789103456789，点击查看")
        LedgerStore(app).use {
            it.settle(now)
            assertEquals(Source.WECHAT,it.pendingSync().single().source)
            assertEquals(1,it.list().count { item -> item.state==LedgerState.FUNDING })
        }
        val log=CaptureTrace.export(app)
        for (secret in listOf("张三","王小明","李四","Abcd","789103456789","0899","627199","12.00","91.21","123.45"))
            assertFalse(secret,log.contains(secret))
        assertTrue(log.contains("订单号") && log.contains("点击查看") && log.contains("已关联扣款 1"))
        assertFalse(CaptureHealth.payload(app,emptyList()).toString().contains("订单号"))
    }

    @Test fun systemSmsHandlerStillRequiresABankSenderAndUserSelection() {
        val sms="example.vendor.messaging"
        org.robolectric.shadows.ShadowTelephony.ShadowSms.setDefaultSmsPackage(sms)
        val debit="尾号0123卡03月05日12:34支出(消费支付宝-商家)50.00元"
        post(1,debit,"95588","example.random.chat")
        post(2,debit,"好友",sms)
        AppSettings(app).setSourceEnabled(Source.BANK,false)
        post(3,debit,"95588",sms)
        LedgerStore(app).use { assertTrue(it.list().isEmpty()) }
        AppSettings(app).setSourceEnabled(Source.BANK,true)
        post(4,debit,"95588",sms)
        LedgerStore(app).use {
            val row=it.list().single()
            assertEquals(5000L,row.amountCents)
            assertEquals(LedgerState.REVIEW,row.state)
            assertTrue(it.pendingSync().isEmpty())
        }
    }

    @Test fun noRetroactiveSamplingAndNoReplayOfAStaleSingleMessage() {
        CaptureTrace.clear(app)
        post(1,"已支付¥14.55","微信支付",wx)
        assertEquals("",CaptureTrace.export(app))
        CaptureTrace.start(app,1)
        post(2,"已支付¥8.90","微信支付",wx) { fields ->
            fields.putParcelableArray(Notification.EXTRA_MESSAGES,arrayOf(Bundle().apply {
                putCharSequence("text","已支付¥8.90"); putLong("time",now-3600000)
            }))
        }
        LedgerStore(app).use { assertEquals(1455L,it.list().single().amountCents) }
        assertFalse(CaptureTrace.report(app).contains("已支付"))
        val old=app.getSharedPreferences("capture_trace_15",0)
        old.edit().remove("days").commit()
        assertFalse(CaptureTrace.active(app))
    }

    @Test fun weekPickerPreviewAndExportOnlyTheSelectedSnapshot() {
        CaptureTrace.clear(app)
        val controller=Robolectric.buildActivity(MainActivity::class.java).setup()
        fun views(root: View):List<View> = listOf(root)+if(root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
        fun dialog()=ShadowAlertDialog.getLatestAlertDialog()
        fun tap(root: View,text: String) {
            views(root).filterIsInstance<Button>().single { it.text.toString()==text }.performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        val a=controller.get()
        try {
            val root=a.window.decorView
            tap(root,"设置");tap(root,"漏记排查")
            tap(dialog().window!!.decorView,"7 天")
            dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(CaptureTrace.until(app)-now>6*86400000L)
            post(11,"你有一笔15.76元的支出，点击查看")
            shadowOf(Looper.getMainLooper()).idle()
            tap(root,"诊断中 · 查看处理记录")
            tap(dialog().window!!.decorView,"预览并导出脱敏诊断")
            val preview=views(dialog().window!!.decorView).filterIsInstance<TextView>().single { it.text.startsWith("指南灯 ") }.text.toString()
            assertTrue(preview.contains("点击查看"))
            dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val intent=shadowOf(a).peekNextStartedActivityForResult().intent
            assertEquals(Intent.ACTION_CREATE_DOCUMENT,intent.action)
            val uri=Uri.parse("content://test/diagnostic.txt")
            val finished=CountDownLatch(1)
            val output=object:ByteArrayOutputStream(){override fun close(){ super.close();finished.countDown() }}
            shadowOf(app.contentResolver).registerOutputStream(uri,output)
            CaptureTrace.event(app,"预览后的事件")
            shadowOf(a).receiveResult(intent,Activity.RESULT_OK,Intent().setData(uri))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(finished.await(3,TimeUnit.SECONDS))
            assertEquals(preview,output.toString("UTF-8"))
            assertFalse(preview.contains("15.76"))
        } finally { controller.pause().stop().destroy() }
    }
}
