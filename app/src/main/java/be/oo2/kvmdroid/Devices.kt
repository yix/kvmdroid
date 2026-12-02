package be.oo2.kvmdroid

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Device(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val host: String = "",
    val useHttps: Boolean = false,
    val username: String = "",
    val keyboardLayout: String? = null,
    val reverseWheel: Boolean = false,
    val tailscaleHost: String = "",
    val zeroTierHost: String = "",
    val videoCodec: String = "h265", // h265 | h264
    val mac: Boolean = false, // remote computer runs macOS: ⌘/⌥ labels, Mac shortcuts, Ctrl↔Cmd swap
) {
    val displayName get() = name.ifBlank { "NanoKVM" }

    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("host", host); put("useHTTPS", useHttps)
        put("username", username); keyboardLayout?.let { put("keyboardLayout", it) }
        if (reverseWheel) put("reverseWheel", true)
        put("tailscaleHost", tailscaleHost); put("zeroTierHost", zeroTierHost); put("videoCodec", videoCodec)
        if (mac) put("mac", true)
    }

    companion object {
        fun fromJson(o: JSONObject) = Device(
            id = o.getString("id"), name = o.optString("name"), host = o.optString("host"),
            useHttps = o.optBoolean("useHTTPS"), username = o.optString("username"),
            keyboardLayout = o.optString("keyboardLayout").ifBlank { null },
            reverseWheel = o.optBoolean("reverseWheel"), tailscaleHost = o.optString("tailscaleHost"),
            zeroTierHost = o.optString("zeroTierHost"), videoCodec = o.optString("videoCodec", "h265"),
            mac = o.optBoolean("mac"),
        )
    }
}

/** Device list in SharedPreferences; passwords AES-GCM encrypted with an Android Keystore key. */
class DeviceStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("devices", Context.MODE_PRIVATE)
    private val secrets = ctx.getSharedPreferences("secrets", Context.MODE_PRIVATE)

    fun load(): List<Device> = runCatching {
        val a = JSONArray(prefs.getString("devices", "[]"))
        List(a.length()) { Device.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun saveAll(list: List<Device>) =
        prefs.edit().putString("devices", JSONArray(list.map { it.toJson() }).toString()).apply()

    fun upsert(d: Device) = saveAll(load().let { l -> if (l.any { it.id == d.id }) l.map { if (it.id == d.id) d else it } else l + d })

    fun get(id: String) = load().firstOrNull { it.id == id }

    fun delete(id: String) {
        saveAll(load().filterNot { it.id == id })
        secrets.edit().remove(id).apply()
    }

    fun password(id: String): String? = secrets.getString(id, null)?.let { enc ->
        runCatching {
            val raw = Base64.decode(enc, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12))
        }.getOrNull()
    }

    fun setPassword(id: String, password: String) {
        if (password.isEmpty()) return secrets.edit().remove(id).apply()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(password.toByteArray())
        secrets.edit().putString(id, Base64.encodeToString(out, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    private companion object { const val ALIAS = "kvm-passwords" }
}
