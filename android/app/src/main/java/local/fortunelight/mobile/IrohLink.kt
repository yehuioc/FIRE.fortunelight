package local.fortunelight.mobile

import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.Closeable

/** One ephemeral endpoint per job. The QR pins the desktop, never a relay-supplied identity. */
internal class IrohLink(private val pin: String) : Closeable {
    private var endpoint: Endpoint? = null
    private var connection: Connection? = null
    private val relay = "https://aps1-1.relay.n0.iroh.link."

    fun exchange(body: ByteArray, limit: Int): ByteArray = runBlocking {
        require(body.size <= 8192)
        withTimeout(25_000L) {
            val peer = connection ?: run {
                val local = Endpoint.bind(EndpointOptions(preset = presetMinimal(),
                    relayMode = RelayMode.customFromUrls(listOf(relay))))
                endpoint = local
                val address = EndpointAddr(EndpointId.fromString(pin), relay, emptyList())
                local.connect(address, "fortune-light/1".toByteArray()).also { connection = it }
            }
            peer.openBi().use { stream ->
                stream.send().use { it.writeAll(body); it.finish() }
                stream.recv().use { it.readToEnd(limit.toUInt()) }
            }
        }
    }

    override fun close() {
        connection?.use { runCatching { it.close(0L, byteArrayOf()) } }
        endpoint?.use { runCatching { runBlocking { withTimeout(3000L) { it.shutdown() } } } }
        connection = null
        endpoint = null
    }
}
