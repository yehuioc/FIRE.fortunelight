package local.fortunelight.mobile

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Pairing(val host: String, val port: Int, val pin: String, val token: String, val history: Boolean = false) {
    val remote get() = host == "iroh" && port == 0
    companion object {
        fun privateHost(host: String): Boolean {
            if (!host.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+"))) return false
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 } || octets.joinToString(".") != host) return false
            return octets[0] == 10 || octets[0] == 172 && octets[1] in 16..31 || octets[0] == 192 && octets[1] == 168
        }
        fun fromCode(code: String): Pairing {
            require(code.startsWith("fortune1:") && code.length <= 4096) { "配对码格式不正确" }
            val raw = Base64.decode(code.substring(9), Base64.URL_SAFE or Base64.NO_WRAP)
            return fromJson(JSONObject(String(raw, Charsets.UTF_8)))
        }
        fun fromJson(j: JSONObject): Pairing {
            val host = j.getString("host")
            val port = j.getInt("port")
            val pin = j.getString("pin").lowercase()
            val token = j.getString("token")
            if (host == "iroh") {
                require(port == 0 && token.matches(Regex("[A-Za-z0-9_-]{43}"))) { "跨网配对码无效" }
            } else {
                require(privateHost(host)) { "仅允许私有局域网地址或跨网配对码" }
                require(port in 1..65535) { "端口无效" }
            }
            require(pin.matches(Regex("[a-f0-9]{64}"))) { "证书指纹无效" }
            require(token.length in 16..512 && token.all { it.code in 33..126 }) { "配对令牌无效" }
            return Pairing(host, port, pin, token, j.optBoolean("history", false))
        }
    }
    fun json(): String = JSONObject().put("host", host).put("port", port).put("pin", pin).put("token", token).put("history", history).toString()
}

class AppSettings(private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("light_settings", Context.MODE_PRIVATE) }
    // Only the reminder clock lives in device-protected storage; ledger and pairing stay locked.
    private val reminders = context.createDeviceProtectedStorageContext().getSharedPreferences("reminder_clock", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(v) { prefs.edit().putBoolean("enabled", v).commit() }
    var lightMode: LightMode
        get() = LightMode.entries.find { it.name == prefs.getString("light_mode", null) } ?: LightMode.CENTER
        set(value) = synchronized(FreedomBasis) {
            prefs.edit().putString("light_mode", value.name).apply()
            if (value == LightMode.OFF) FreedomBasis.clear(context)
        }
    var lightBasisEnabled: Boolean
        get() = prefs.getBoolean("light_basis", false)
        set(value) = synchronized(FreedomBasis) {
            prefs.edit().putBoolean("light_basis", value).commit()
            if (!value) FreedomBasis.clear(context)
        }
    fun sourceEnabled(source: Source): Boolean = prefs.getBoolean("source_${source.name}", false)
    fun setSourceEnabled(source: Source, value: Boolean) { prefs.edit().putBoolean("source_${source.name}", value).commit() }
    var reminderEnabled: Boolean
        get() = reminders.getBoolean("reminder", true)
        set(v) { reminders.edit().putBoolean("reminder", v).commit() }
    var reminderHour: Int
        get() = reminders.getInt("hour", 21)
        set(v) { reminders.edit().putInt("hour", v).commit() }
    var reminderMinute: Int
        get() = reminders.getInt("minute", 30)
        set(v) { reminders.edit().putInt("minute", v).commit() }
    var lastReminderAlertDate: String
        get() = reminders.getString("last_alert", "") ?: ""
        set(v) { reminders.edit().putString("last_alert", v).commit() }
    var lastReminderDate: String
        get() = prefs.getString("last_reminder", "") ?: ""
        set(v) { prefs.edit().putString("last_reminder", v).commit() }
    var lastSync: Long
        get() = prefs.getLong("last_sync", 0L)
        set(v) { prefs.edit().putLong("last_sync", v).commit() }
    var syncStatus: String
        get() = prefs.getString("sync_status", "尚未同步") ?: "尚未同步"
        set(v) { prefs.edit().putString("sync_status", v.take(180)).commit() }
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("fortune_pair", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("fortune_pair", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun savePairing(pairing: Pairing) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val blob = cipher.iv + cipher.doFinal(pairing.json().toByteArray(Charsets.UTF_8))
        synchronized(FreedomBasis) {
            LedgerStore(context).use { Mirror.clear(it.writableDatabase) }
            clearDesktopStatus()
            check(prefs.edit().putBoolean("remote_enabled", pairing.remote).putString("pairing", Base64.encodeToString(blob, Base64.NO_WRAP)).commit())
            FreedomBasis.clear(context)
        }
    }
    val remoteEnabled get() = prefs.getBoolean("remote_enabled", false)
    fun pairing(): Pairing? = runCatching {
        val encoded = prefs.getString("pairing", null) ?: return null
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        }
        Pairing.fromJson(JSONObject(String(cipher.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8)))
    }.getOrNull()
    private fun clearDesktopStatus() {
        context.getSharedPreferences("capture_health", Context.MODE_PRIVATE).edit()
            .remove("summaries").remove("sync_failure_since").commit()
        lastSync = 0L
        syncStatus = "等待首次连接电脑"
    }
    fun clearPairing() = synchronized(FreedomBasis) {
        LedgerStore(context).use { Mirror.clear(it.writableDatabase) }
        clearDesktopStatus()
        prefs.edit().remove("remote_enabled").remove("pairing").commit()
        FreedomBasis.clear(context)
    }
}
