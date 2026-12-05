package Shirakawa.LocalCueWord.llm

import java.io.IOException
import java.net.URI

/**
 * 出站地址策略：带 API Key 的请求，公网地址必须 https；只有本机 / 内网地址允许 http。
 * 只按地址字面判断，不做 DNS 解析（避免被解析结果欺骗，也不产生额外网络请求）。
 */
object NetPolicy {
    fun isPrivateHost(hostRaw: String): Boolean {
        val host = hostRaw.trim('[', ']').lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") || host.endsWith(".internal")) return true
        if (!host.contains('.') && !host.contains(':')) return true // 内网机器名，如 http://nas:8080
        val v4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(host)
        if (v4 != null) {
            val (a, b) = v4.groupValues[1].toInt() to v4.groupValues[2].toInt()
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
                (a == 169 && b == 254) || (a == 100 && b in 64..127) // 100.64/10：Tailscale 等
        }
        if (host.contains(':')) return host == "::1" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80")
        return false
    }

    /** 校验 API 地址；不合规抛 IOException（消息是给用户看的）。 */
    fun requireSafeApiUrl(url: String) {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: throw IOException("接口地址格式不对")
        val scheme = uri.scheme?.lowercase()
        val host = uri.host ?: throw IOException("接口地址里没有主机名")
        when (scheme) {
            "https" -> Unit
            "http" -> if (!isPrivateHost(host)) throw IOException("为了保护你的 API Key，公网接口必须使用 https://（当前是 http://$host）。局域网、本机地址不受限制。")
            else -> throw IOException("不支持的协议：$scheme")
        }
    }
}
