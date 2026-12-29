package local.fortunelight.mobile

import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.ZoneId
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

data class SyncReply(val accepted: Boolean, val retry: Boolean, val message: String, val errorCode: String? = null)

class PinnedClient(private val pairing: Pairing) : java.io.Closeable {
    private val remote = if (pairing.remote) IrohLink(pairing.pin) else null
    override fun close() { remote?.close() }
    companion object {
        fun certificateMatches(cert: X509Certificate, pairing: Pairing): Boolean {
            cert.checkValidity()
            val pin = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
            val hostMatch = cert.subjectAlternativeNames?.any { it[0] == 7 && it[1]?.toString() == pairing.host } == true
            return MessageDigest.isEqual(pin.toByteArray(), pairing.pin.toByteArray()) && hostMatch
        }
        fun payload(entry: LedgerEntry): JSONObject {
            require(entry.amountCents != null && entry.amountCents > 0)
            require(entry.kind in setOf(Kind.EXPENSE, Kind.INCOME, Kind.REFUND))
            require(entry.kind != Kind.REFUND || !entry.originalId.isNullOrBlank())
            val payload = JSONObject().put("id", entry.id)
                .put("date", Instant.ofEpochMilli(entry.occurredAt).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString())
                .put("amount_cents", entry.amountCents).put("kind", entry.kind.name.lowercase())
                .put("source", entry.source.name.lowercase()).put("merchant", entry.merchant.take(80))
                .put("original_id", entry.originalId ?: JSONObject.NULL)
            // Legacy outbox rows retain the exact old request shape, including lost-response retries.
            if (entry.capturedAt > 0) payload.put("captured_at", entry.capturedAt)
                .put("capture_mode", entry.captureMode)
                .put("order_hash", entry.orderHash ?: JSONObject.NULL)
            return payload
        }
    }
    fun send(entry: LedgerEntry): SyncReply {
        val (code, response) = request("/v1/entries", payload(entry))
        val error = response?.optString("error", "") ?: ""
        return when {
            code == 200 && response?.optString("status") in setOf("applied", "duplicate") -> SyncReply(true, false, "同步成功")
            code == 401 || code == 403 -> SyncReply(false, true, "配对授权已失效，请在 Windows 重新配对；账目仍保留")
            code == 409 && error in setOf("ledger_not_ready", "original_not_synced") -> SyncReply(false, true, "等待 Windows 原账或账本就绪")
            code == 422 || code == 409 -> SyncReply(false, false, when (error) {
                "refund_exceeds_expense" -> "退款超过原支出，请核对金额或原账"
                "original_changed", "entry_conflict" -> "Windows 账目存在冲突，请核对后重试"
                else -> "Windows 拒收此笔（$code），请核对金额、类型和原账"
            }, if (error in setOf("refund_exceeds_expense", "original_changed", "entry_conflict")) error else "invalid_entry")
            code in 300..399 -> SyncReply(false, true, "已拒绝服务器重定向，请核对配对地址")
            else -> SyncReply(false, true, "Windows 暂未确认（HTTP $code），稍后重试")
        }
    }
    fun health(payload: JSONObject): JSONObject {
        val (code, response) = request("/v1/device-health", payload)
        check(code == 200 && response != null) { "device_health_http_$code" }
        return response
    }
    fun history(revision: String): JSONObject {
        require(pairing.history)
        val (code, result) = request("/v1/history", JSONObject().put("revision", revision), 8 * 1024 * 1024)
        check(code == 200 && result != null) { "history_http_$code" }
        return result
    }
    private fun request(path: String, payload: JSONObject, limit: Int = 512 * 1024): Pair<Int, JSONObject?> {
        if (remote != null) {
            val request = JSONObject().put("route", path).put("token", pairing.token).put("body", payload)
            val reply = JSONObject(String(remote.exchange(request.toString().toByteArray(), limit + 256), Charsets.UTF_8))
            return reply.getInt("code") to reply.getJSONObject("body")
        }
        require(Pairing.privateHost(pairing.host))
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { throw CertificateException("No client trust") }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty() || !certificateMatches(chain[0], pairing)) throw CertificateException("Certificate pin/host mismatch")
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
        val connection = URL("https://${pairing.host}:${pairing.port}$path").openConnection() as HttpsURLConnection
        return try {
            connection.sslSocketFactory = tls.socketFactory
            connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { host, session ->
                host == pairing.host && runCatching { certificateMatches(session.peerCertificates[0] as X509Certificate, pairing) }.getOrDefault(false)
            }
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Bearer ${pairing.token}")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val requestBody = payload.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(requestBody.size)
            connection.doOutput = true
            connection.outputStream.use { it.write(requestBody) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use {
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = it.read(buffer)
                    if (read < 0) break
                    check(bytes.size() + read <= limit) { "response_too_large" }
                    bytes.write(buffer, 0, read)
                }
                bytes.toString("UTF-8")
            } ?: ""
            val response = runCatching { JSONObject(body) }.getOrNull()
            code to response
        } finally { connection.disconnect() }
    }
}
