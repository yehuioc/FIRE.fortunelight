package local.fortunelight.mobile

import android.app.Application
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DesktopRoundTripTest {
    @Test(timeout = 90000) fun paymentSurvivesLostAckAndMatchesOfficialOrderOnce() = roundTrip(false)

    @Test(timeout = 150000) fun encryptedRelayRoundTrip() {
        assumeTrue(System.getenv("FORTUNE_TEST_RELAY") == "1")
        roundTrip(true)
    }

    private fun roundTrip(remote: Boolean) {
        val root = File(requireNotNull(System.getProperty("fortune.projectDir"))).parentFile
        val python = File(root, ".venv/Scripts/python.exe")
        assumeTrue("Requires Windows project venv with phone dependencies", python.isFile)
        val host = if (remote) "iroh" else NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().first { it.isSiteLocalAddress && Pairing.privateHost(it.hostAddress!!) }.hostAddress
        val peer = ProcessBuilder(python.absolutePath, "-B", "tests/android_receiver.py", host)
            .directory(root).redirectErrorStream(true).start()
        try {
            val output = peer.inputStream.bufferedReader()
            val code = output.readLine()
            if (code == null || !code.startsWith("fortune1:")) fail("Could not start synthetic peer: " + code + output.readText())
            val pair = Pairing.fromCode(code)
            assertTrue(pair.history)
            assertEquals(remote, pair.remote)
            val context = RuntimeEnvironment.getApplication()
            context.deleteDatabase("capture-outbox.db")
            Notices.channels(context)
            val test = CaptureRules.parseNotification("com.tencent.mm", "微信支付",
                "支付成功，支付金额：￥12.30\n商户：测试便利店\n微信支付单号：420000123456789",
                System.currentTimeMillis(), "event")!!
            PinnedClient(pair).use { client ->
                LedgerStore(context).use { queue ->
                    val empty = client.history("")
                    Mirror.accept(queue.writableDatabase,empty)
                    assertEquals(0,empty.getJSONArray("rows").length())
                    assertTrue(queue.record(test))
                    assertEquals(1230L,Mirror.read(queue.readableDatabase)!!.spent)
                    queue.settle(System.currentTimeMillis(), automaticOnly = remote)
                    val entry = queue.beginSync(queue.pendingSync().single().id)!!
                    assertEquals("passive", entry.captureMode)
                    assertTrue(client.send(entry).accepted)
                    // Simulate process death before persisting the acknowledgement.
                }
            }
            PinnedClient(pair).use { client ->
                LedgerStore(context).use { queue ->
                    val retry = queue.beginSync(queue.pendingSync().single().id)!!
                    assertTrue(client.send(retry).accepted)
                    queue.markSynced(retry.id, retry)
                    assertTrue(queue.pendingSync().isEmpty())
                    // ACK arrived but the history response was lost. No lamp flicker or drop.
                    assertEquals(1230L,Mirror.read(queue.readableDatabase)!!.spent)
                    val mirror = client.history(Mirror.revision(queue.readableDatabase))
                    assertFalse(mirror.toString().contains("测试便利店"))
                    Mirror.accept(queue.writableDatabase,mirror)
                    assertEquals(1230L,Mirror.read(queue.readableDatabase)!!.spent)
                    assertEquals(0,Mirror.read(queue.readableDatabase)!!.local)
                    assertEquals(1,Mirror.page(queue.readableDatabase,0,20).size)
                    val unchanged = client.history(Mirror.revision(queue.readableDatabase))
                    assertFalse(unchanged.has("rows"))
                    Mirror.accept(queue.writableDatabase,unchanged)
                    assertTrue(queue.pendingSync().isEmpty())
                    val result = client.health(CaptureHealth.payload(context, queue.list()))
                    assertEquals(2, result.getJSONArray("summaries").length())
                    assertFalse(result.has("light_basis"))

                    val settings = AppSettings(context)
                    settings.lightBasisEnabled = true
                    val optedIn = client.health(CaptureHealth.payload(context, queue.list()))
                    val basis = optedIn.getJSONObject("light_basis")
                    assertEquals(10_000.0, basis.getDouble("daily_cost_cents"), 0.0)
                    assertEquals(-0.123, basis.getDouble("net_days"), 1e-9)
                    CaptureHealth.acceptSummaries(context, optedIn)
                    val now = System.currentTimeMillis()
                    queue.addManual(now, 30_000, Kind.INCOME, "离线收入")
                    queue.addManual(now, 70_000, Kind.TRANSFER, "不参与折算")
                    val due = queue.addManual(now, 1230, Kind.EXPENSE, "离线消费")
                    val payment = queue.list().single { it.id == due }
                    assertEquals(-2.952, FreedomBasis.impact(context, payment)!!.hours, 1e-9)

                    settings.lightBasisEnabled = false
                    assertNull(FreedomBasis.impact(context, payment))
                    settings.lightBasisEnabled = true
                    assertNull(FreedomBasis.impact(context, payment))
                }
            }
            peer.outputStream.bufferedWriter().use { it.write("verify\n") }
            assertTrue(peer.waitFor(15, TimeUnit.SECONDS))
            assertEquals(output.readText(), 0, peer.exitValue())
        } finally {
            peer.outputStream.close()
            if (!peer.waitFor(5, TimeUnit.SECONDS)) peer.destroyForcibly()
        }
    }
}
