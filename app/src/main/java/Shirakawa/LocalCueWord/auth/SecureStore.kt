package Shirakawa.LocalCueWord.auth

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 用 Android Keystore 里的 AES-256-GCM 密钥保护 API Key / Hugging Face Token / 搜索 Key / 局域网口令。
 * 密钥由系统保管，不可导出；SharedPreferences 里只留 "enc:v1:" + Base64(IV + 密文)。
 * 兼容旧版本：读到没有前缀的明文会照常使用，并在读取时自动改写成密文（透明迁移）。
 * 日志里永远不打印密钥内容。
 */
object SecureStore {
    private const val TAG = "SecureStore"
    private const val ALIAS = "chubaichuan_secret_v1"
    const val PREFIX = "enc:v1:"

    private fun key(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }.onFailure { Log.w(TAG, "keystore unavailable: ${it.javaClass.simpleName}") }.getOrNull()

    fun isSealed(s: String?) = s != null && s.startsWith(PREFIX)

    /** 加密。Keystore 不可用（极少数定制 ROM）时退回明文，保证功能可用，不会丢凭据。 */
    fun seal(plain: String): String {
        if (plain.isEmpty() || isSealed(plain)) return plain
        val k = key() ?: return plain
        return runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k) }
            PREFIX + Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        }.getOrElse { Log.w(TAG, "seal failed: ${it.javaClass.simpleName}"); plain }
    }

    /** 解密；没有前缀的当作旧版明文原样返回；解不开（密钥丢失）返回空串。 */
    fun open(stored: String?): String {
        if (stored.isNullOrEmpty()) return ""
        if (!isSealed(stored)) return stored
        val k = key() ?: return ""
        return runCatching {
            val raw = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, raw.copyOfRange(0, 12))) }
            String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        }.getOrElse { Log.w(TAG, "open failed: ${it.javaClass.simpleName}"); "" }
    }

    /** 读一项敏感配置；旧明文会顺手改写成密文。 */
    fun getSecret(sp: SharedPreferences, name: String): String {
        val stored = sp.getString(name, "") ?: ""
        if (stored.isNotEmpty() && !isSealed(stored)) {
            val sealed = seal(stored)
            if (sealed != stored) sp.edit().putString(name, sealed).apply()
            return stored
        }
        return open(stored)
    }

    fun putSecret(sp: SharedPreferences, name: String, value: String) {
        sp.edit().putString(name, seal(value)).apply()
    }

    /** 一次性把所有已知的敏感项迁移为密文（启动时、恢复备份后调用）。 */
    fun migrateAll(c: Context) {
        runCatching {
            val llm = c.getSharedPreferences("llm_prefs", Context.MODE_PRIVATE)
            llm.all.keys.filter { it == "api_key" || it.startsWith("search_key_") }.forEach { getSecret(llm, it) }
            llm.getString("api_profiles", null)?.let { raw ->
                val a = JSONArray(raw); var changed = false
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i); val k = o.optString("key")
                    if (k.isNotEmpty() && !isSealed(k)) { o.put("key", seal(k)); changed = true }
                }
                if (changed) llm.edit().putString("api_profiles", a.toString()).apply()
            }
            getSecret(c.getSharedPreferences("hf_auth", Context.MODE_PRIVATE), "hf_token")
            getSecret(c.getSharedPreferences("settings", Context.MODE_PRIVATE), "lan_api_token")
        }.onFailure { Log.w(TAG, "migrate failed: ${it.javaClass.simpleName}") }
    }
}
