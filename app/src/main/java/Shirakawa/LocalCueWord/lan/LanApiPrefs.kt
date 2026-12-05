package Shirakawa.LocalCueWord.lan

import android.content.Context
import android.content.SharedPreferences
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Collections

/**
 * 本地 HTTP 接口（端口 5488）的配置读写与工具方法。
 * 与 MainActivity 共用同一个 "settings" SharedPreferences。
 */
object LanApiPrefs {
    const val PREFS_NAME = "settings"
    const val KEY_ENABLED = "lan_api_enabled"       // 是否启用 HTTP 接口（后台常驻服务）
    const val KEY_ALLOW_LAN = "lan_api_allow_lan"   // 是否允许局域网访问（关闭则仅本机）
    const val KEY_TOKEN = "lan_api_token"           // 局域网访问时要求的口令
    const val PORT = 5488

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun allowLan(context: Context): Boolean = prefs(context).getBoolean(KEY_ALLOW_LAN, false)

    /** 取口令；没有则自动生成一个并保存。 */
    fun token(context: Context): String {
        val p = prefs(context)
        val existing = Shirakawa.LocalCueWord.auth.SecureStore.getSecret(p, KEY_TOKEN)
        if (existing.isNotEmpty()) return existing
        val fresh = newToken()
        Shirakawa.LocalCueWord.auth.SecureStore.putSecret(p, KEY_TOKEN, fresh)
        return fresh
    }

    fun regenerateToken(context: Context): String {
        val fresh = newToken()
        Shirakawa.LocalCueWord.auth.SecureStore.putSecret(prefs(context), KEY_TOKEN, fresh)
        return fresh
    }

    private fun newToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 本机所有可用的 IPv4 地址，私网地址排在前面。 */
    fun localIpv4Addresses(): List<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress }
            .sortedBy { if (it.isSiteLocalAddress) 0 else 1 }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())
}
