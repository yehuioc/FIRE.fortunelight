package local.fortunelight.mobile

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w420dp-h880dp-mdpi")
class MirrorTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val today = LocalDate.of(2024,10,16)
    private val timestamp = today.atTime(12,0).atZone(Mirror.zone).toInstant().toEpochMilli()
    private fun sample(): JSONObject {
        val rows = JSONArray().put(JSONArray().put("2024-10-07").put(4000000).put("收入").put(false))
        repeat(679) { rows.put(JSONArray().put(today.toString()).put(-246).put("正餐").put(false)) }
        return JSONObject().put("rows",rows).put("as_of",today.toString()).put("revision","first")
            .put("registered",JSONArray().put("2024-10-15")).put("assets",1100000)
            .put("past",9846).put("show_past",true).put("future",19374).put("manual",-1).put("override",0)
    }
    @Test fun upgradeFrom12RetainsPendingEntryAndDoesNotReplayIt() = checkUpgrade(4)
    @Test fun upgradeFrom15RetainsPendingEntryAndMirrorWithoutReplaying() = checkUpgrade(5)

    private fun checkUpgrade(version: Int) {
        context.deleteDatabase("capture-outbox.db")
        val id = "legacy-pending"
        // Use the actual pre-1.5.1 schema. Relabelling a current DB leaves new columns behind.
        context.openOrCreateDatabase("capture-outbox.db",0,null).use { db ->
            db.execSQL("""CREATE TABLE entries (
                id TEXT PRIMARY KEY, occurred_at INTEGER NOT NULL, amount_cents INTEGER,
                merchant TEXT NOT NULL, source TEXT NOT NULL, kind TEXT NOT NULL, state TEXT NOT NULL,
                original_id TEXT, possible_duplicate_id TEXT, last_error TEXT,
                reliable INTEGER NOT NULL, user_confirmed INTEGER NOT NULL DEFAULT 0,
                evidence_id TEXT, original_evidence_id TEXT, captured_at INTEGER NOT NULL DEFAULT 0,
                order_hash TEXT, light_feedback_committed INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL("CREATE TABLE events (event_key TEXT PRIMARY KEY, entry_id TEXT NOT NULL)")
            db.execSQL("CREATE TABLE delivery_inflight (entry_id TEXT PRIMARY KEY)")
            db.execSQL("CREATE UNIQUE INDEX platform_evidence ON entries(source, evidence_id) WHERE evidence_id IS NOT NULL")
            db.execSQL("CREATE INDEX candidates ON entries(amount_cents, occurred_at)")
            db.execSQL("CREATE INDEX pending_light ON entries(kind,amount_cents) WHERE light_feedback_committed=1 AND state IN ('OBSERVED','READY')")
            db.execSQL("""INSERT INTO entries(id,occurred_at,amount_cents,merchant,source,kind,state,reliable,user_confirmed,light_feedback_committed)
                VALUES(?,?,1100,'测试','MANUAL','EXPENSE','READY',1,1,1)""", arrayOf<Any>(id,timestamp))
            if (version == 5) {
                Mirror.create(db)
                Mirror.accept(db,sample())
            }
            db.version = version
        }
        LedgerStore(context) { fail("upgrade replayed a payment") }.use { store ->
            assertEquals(id,store.pendingSync().single().id)
            if (version == 4) {
                assertNull(Mirror.read(store.readableDatabase))
                Mirror.accept(store.writableDatabase,sample())
            }
            assertEquals(1,Mirror.read(store.readableDatabase,today)!!.local)
            assertEquals(1100L,store.pendingSync().single().amountCents)
        }
    }
    @Test fun desktopAndWechatGoldenLedgerOfflineEditRecoveryAndPartialDownload() {
        context.deleteDatabase("capture-outbox.db")
        val id = LedgerStore(context).use { store ->
            val db = store.writableDatabase
            Mirror.accept(db,sample())
            assertTrue(store.list().isEmpty())
            val m = Mirror.read(db,today)!!
            assertEquals(228,m.columns)
            assertEquals(29220,m.total)
            assertEquals(setOf(9845),m.registered)
            assertEquals(294L,m.lit)
            assertEquals(65L,m.blue)
            assertEquals(229L,m.income)
            assertEquals(20,Mirror.page(db,660,22).size)
            store.addManual(timestamp,6000,Kind.EXPENSE,"离线消费")
        }
        LedgerStore(context).use { store ->
            val db = store.writableDatabase
            val m = Mirror.read(db,today)!!
            assertEquals(284L,m.lit)
            assertEquals(63L,m.blue)
            assertEquals(221L,m.income)
            assertEquals(294L,Mirror.read(db,today,id)!!.lit)
            val broken = sample()
            broken.getJSONArray("rows").put(JSONArray().put("broken"))
            assertTrue(runCatching { Mirror.accept(db,broken) }.isFailure)
            assertEquals(m,Mirror.read(db,today))
            val tomorrow = Mirror.read(db,today.plusDays(1))!!
            assertEquals(m.total,tomorrow.total)
            assertEquals(m.past+1,tomorrow.past)
            assertTrue(tomorrow.lit>m.lit)
            assertEquals(0L,tomorrow.spent)
            assertEquals(id,store.pendingSync().single().id)
            store.addManual(timestamp,6000,Kind.REFUND,"退款",id)
            assertEquals(294L,Mirror.read(db,today)!!.lit)
            Mirror.clear(db)
            assertNull(Mirror.read(db,today))
            assertEquals(2,store.list().size)
        }
    }
    private fun children(root: View): List<View> = listOf(root) + if (root is ViewGroup)
        (0 until root.childCount).flatMap { children(root.getChildAt(it)) } else emptyList()

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homeAndControlsRenderRealCellsAndOfflineHistory() {
        context.deleteDatabase("capture-outbox.db")
        LedgerStore(context).use { store -> Mirror.accept(store.writableDatabase,sample()) }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val root = controller.get().window.decorView
            fun draw(name: String) {
                root.measure(View.MeasureSpec.makeMeasureSpec(420,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(880,View.MeasureSpec.EXACTLY))
                root.layout(0,0,420,880)
                val bitmap=Bitmap.createBitmap(420,880,Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                val dest=File(System.getProperty("fortune.projectDir"),"app/build/reports/light-frames/$name.png")
                dest.parentFile!!.mkdirs()
                dest.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
                bitmap.recycle()
            }
            fun tap(label: String) = children(root).filterIsInstance<Button>().single { it.text.toString()==label }.performClick()
            draw("home")
            val grid = children(root).filterIsInstance<LifeGridView>().single()
            assertTrue(grid.width>200 && grid.height>120)
            for (action in listOf("全景","＋","−","末灯","今天")) {
                tap(action)
                assertEquals(228,grid.map.columns)
                assertEquals(29220,grid.map.total)
            }
            tap("全景")
            draw("overview")
            tap("查看电脑流水")
            tap("下一页")
            assertTrue(children(root).filterIsInstance<Button>().any { it.text.toString()=="第 2 页" })
        } finally { controller.pause().stop().destroy() }
    }
}
