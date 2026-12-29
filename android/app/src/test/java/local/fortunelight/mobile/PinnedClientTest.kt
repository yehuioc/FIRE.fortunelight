package local.fortunelight.mobile

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PinnedClientTest {
    @Test(timeout = 90000) fun actualPinnedHttpsAcceptsOnlyAcknowledgedEntriesAndRejectsWrongPinAndRedirect() {
        val host = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress && Pairing.privateHost(it.hostAddress!!) }?.hostAddress
            ?: throw AssertionError("TLS integration requires a local RFC1918 IPv4 interface")
        val allowedTemp = File(requireNotNull(System.getProperty("java.io.tmpdir"))).canonicalFile
        val project = File(requireNotNull(System.getProperty("fortune.projectDir"))).canonicalPath
        require(allowedTemp.path.startsWith(project + File.separator)) { "Use build.ps1 so temporary output stays inside the project" }
        val directory = Files.createTempDirectory("fortune-pinned-client-").toFile()
        require(directory.canonicalPath.startsWith(allowedTemp.path + File.separator))
        val storeFile = File(directory, "server.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool.exe").takeIf { it.exists() }
            ?: File(System.getProperty("java.home"), "bin/keytool")
        val process = ProcessBuilder(keytool.absolutePath, "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=Fortune synthetic TLS", "-ext", "SAN=IP:$host", "-keystore", storeFile.absolutePath,
            "-storetype", "PKCS12", "-storepass", "synthetic-test-only", "-noprompt").redirectErrorStream(true).start()
        val keyOutput = process.inputStream.bufferedReader().readText()
        assertEquals(keyOutput, 0, process.waitFor())
        val keyStore = KeyStore.getInstance("PKCS12").apply { storeFile.inputStream().use { load(it, "synthetic-test-only".toCharArray()) } }
        val cert = keyStore.getCertificate("test") as X509Certificate
        val pin = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, "synthetic-test-only".toCharArray()) }
        // Use the same Android-compatible provider as the client in Robolectric. Mixing SunJSSE
        // with Robolectric's Conscrypt AlgorithmParameters breaks unsupported binary EC curves.
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val status = AtomicInteger(200)
        val calls = AtomicInteger(0)
        val validRequests = AtomicBoolean(true)
        val running = AtomicBoolean(true)
        val serverFailure = AtomicReference("none")
        val server = tls.serverSocketFactory.createServerSocket() as SSLServerSocket
        server.bind(InetSocketAddress(host, 0))
        val worker = Thread {
            while (running.get()) try {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().buffered()
                    fun line(): String {
                        val bytes = java.io.ByteArrayOutputStream()
                        while (bytes.size() < 8192) {
                            val byte = input.read()
                            if (byte == -1 || byte == 10) break
                            if (byte != 13) bytes.write(byte)
                        }
                        return bytes.toString("UTF-8")
                    }
                    val first = line()
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val header = line()
                        if (header.isEmpty()) break
                        val parts = header.split(':', limit = 2)
                        if (parts.size == 2) headers[parts[0].lowercase()] = parts[1].trim()
                    }
                    val size = headers["content-length"]?.toIntOrNull() ?: 0
                    val bytes = ByteArray(size.coerceIn(0, 8192))
                    var count = 0
                    while (count < bytes.size) { val read = input.read(bytes, count, bytes.size - count); if (read < 0) break; count += read }
                    val payload = String(bytes, 0, count, Charsets.UTF_8)
                    if (!first.startsWith("POST /v1/entries ") || headers["authorization"] != "Bearer synthetic-token-123456" || !payload.contains("\"amount_cents\":1234")) validRequests.set(false)
                    calls.incrementAndGet()
                    val code = status.get()
                    val body = when(code) { 200 -> "{\"status\":\"applied\"}"; 422 -> "{\"error\":\"refund_exceeds_expense\"}"; else -> "{\"error\":\"test\"}" }.toByteArray()
                    val redirect = if (code == 302) "Location: https://example.invalid/private-data\r\n" else ""
                    val head = "HTTP/1.1 $code Test\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n${redirect}Connection: close\r\n\r\n"
                    socket.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
                }
            } catch (e: java.io.IOException) { serverFailure.set("${e.javaClass.simpleName}: ${e.message}") }
            catch (e: Throwable) { serverFailure.set(e.stackTraceToString().take(4000)); running.set(false); server.close() }
        }.apply { name = "fortune-test-https"; isDaemon = true; start() }
        try {
            val pairing = Pairing(host, server.localPort, pin, "synthetic-token-123456")
            val item = LedgerEntry(UUID.randomUUID().toString(), System.currentTimeMillis(), 1234, "合成测试", Source.MANUAL, Kind.EXPENSE, LedgerState.READY)
            val positive = try { PinnedClient(pairing).send(item) } catch (e: Exception) { throw AssertionError("Synthetic TLS server: ${serverFailure.get()}; accepted HTTP requests: ${calls.get()}", e) }
            assertTrue(positive.accepted)
            assertTrue(PinnedClient.certificateMatches(cert, pairing))
            assertFalse(PinnedClient.certificateMatches(cert, pairing.copy(host = "10.255.255.254")))
            try { PinnedClient(pairing.copy(pin = "0".repeat(64))).send(item); fail("wrong certificate pin accepted") } catch (_: SSLException) { }
            assertEquals("TLS refusal must happen before private payload is sent", 1, calls.get())
            status.set(302)
            val redirect = PinnedClient(pairing).send(item)
            assertFalse(redirect.accepted); assertTrue(redirect.retry)
            status.set(401)
            assertTrue(PinnedClient(pairing).send(item).retry)
            status.set(422)
            val rejected = PinnedClient(pairing).send(item)
            assertFalse(rejected.retry); assertEquals("refund_exceeds_expense", rejected.errorCode)
            assertTrue("all accepted TLS requests carry the expected bearer and structured payload", validRequests.get())
        } finally {
            running.set(false); server.close(); worker.join(2000)
            directory.deleteRecursively()
        }
    }
}
