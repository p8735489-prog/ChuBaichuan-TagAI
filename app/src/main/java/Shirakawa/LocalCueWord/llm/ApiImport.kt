package Shirakawa.LocalCueWord.llm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.zip.ZipInputStream

/** 一套 API 接口配置（名字、地址、Key、模型）。 */
data class ApiProfile(val name: String, val baseUrl: String, val apiKey: String, val model: String = "")

/**
 * API 配置的导入与多方案保存。
 * 做法参考了 RikkaHub / Agora 的思路（自己重写）：地址自动规整、从剪贴板文本智能识别、
 * 从 Cherry Studio / RikkaHub 的备份 zip 里批量读出接口。
 */
object ApiImport {
    /** 规整地址：补协议、去掉末尾斜杠、没写版本号时补 /v1；内网地址默认 http。 */
    fun normalizeBaseUrl(raw: String): String {
        var u = raw.trim().trim('"', '\'', '`', '，', ',', '。')
        if (u.isEmpty()) return ""
        if (!Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(u)) {
            val host = u.substringBefore('/').substringBefore(':')
            val local = host == "localhost" || Regex("^(10\\.|127\\.|192\\.168\\.|172\\.(1[6-9]|2\\d|3[01])\\.)").containsMatchIn(host)
            u = (if (local) "http://" else "https://") + u
        }
        u = u.trimEnd('/')
        u = u.removeSuffix("/chat/completions").trimEnd('/')
        // 路径里已经有 /v1、/v1beta、/api/v3 之类的版本段就不再补
        val path = u.substringAfter("://").substringAfter('/', "")
        if (!Regex("(^|/)(v\\d+[a-z]*|api/v\\d+)(/|$)").containsMatchIn(path)) u += "/v1"
        return u
    }

    /** 从一段文字里找地址和 Key（也认 JSON）。找不到返回 null。 */
    fun parseSmart(text: String): ApiProfile? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("{")) runCatching {
            val o = JSONObject(t)
            fun pick(vararg k: String) = k.firstNotNullOfOrNull { o.optString(it).takeIf { s -> s.isNotBlank() } }.orEmpty()
            val url = pick("base_url", "baseUrl", "baseURL", "apiHost", "api_base", "endpoint", "url")
            if (url.isNotBlank()) return ApiProfile(pick("name", "title").ifBlank { hostOf(url) }, normalizeBaseUrl(url), pick("api_key", "apiKey", "key", "token"), pick("model", "modelId", "model_id"))
        }
        val url = Regex("https?://[^\\s\"'<>，。]+").find(t)?.value
        val key = Regex("(sk-[A-Za-z0-9_\\-]{10,}|AIza[0-9A-Za-z_\\-]{20,}|[A-Za-z0-9_\\-]{32,})").find(t.replace(url ?: "", ""))?.value
            ?: Regex("(?i)(?:api[_ -]?key|key|token|密钥)\\s*[:：=]\\s*([^\\s\"']+)").find(t)?.groupValues?.get(1)
        if (url == null) return null
        val model = Regex("(?i)(?:model|模型)\\s*[:：=]\\s*([^\\s\"',]+)").find(t)?.groupValues?.get(1).orEmpty()
        return ApiProfile(hostOf(url), normalizeBaseUrl(url), key.orEmpty(), model)
    }

    private fun hostOf(url: String) = url.substringAfter("://").substringBefore('/').substringBefore(':').ifBlank { "API" }

    /** 读 Cherry Studio 或 RikkaHub 的备份 zip，取出里面的接口（只要带 Key 或地址的）。 */
    fun fromBackupZip(input: InputStream): List<ApiProfile> {
        var cherry: String? = null
        var rikka: String? = null
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                val n = e.name
                if (n == "data.json" || n == "settings.json") {
                    val text = zip.readBytes().toString(Charsets.UTF_8)
                    if (n == "data.json") cherry = text else rikka = text
                }
            }
        }
        val out = ArrayList<ApiProfile>()
        cherry?.let { out += runCatching { parseCherry(it) }.getOrDefault(emptyList()) }
        rikka?.let { out += runCatching { parseRikka(it) }.getOrDefault(emptyList()) }
        return out.distinctBy { it.baseUrl + "|" + it.apiKey }
    }

    private fun parseCherry(data: String): List<ApiProfile> {
        val persisted = JSONObject(JSONObject(data).getJSONObject("localStorage").getString("persist:cherry-studio"))
        val llm = JSONObject(persisted.getString("llm"))
        val arr = llm.getJSONArray("providers")
        return (0 until arr.length()).mapNotNull { i ->
            val p = arr.getJSONObject(i)
            val key = p.optString("apiKey").trim()
            val host = p.optString("apiHost").trim()
            if (key.isBlank() || host.isBlank()) return@mapNotNull null
            val first = p.optJSONArray("models")?.optJSONObject(0)?.optString("id").orEmpty()
            ApiProfile(p.optString("name").ifBlank { hostOf(host) }, normalizeBaseUrl(host), key.substringBefore(',').trim(), first)
        }
    }

    private fun parseRikka(settings: String): List<ApiProfile> {
        val arr = JSONObject(settings).optJSONArray("providers") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val p = arr.optJSONObject(i) ?: return@mapNotNull null
            val host = p.optString("baseUrl").trim()
            val key = p.optString("apiKey").trim()
            if (host.isBlank() || key.isBlank()) return@mapNotNull null
            val first = p.optJSONArray("models")?.optJSONObject(0)?.optString("modelId").orEmpty()
            ApiProfile(p.optString("name").ifBlank { hostOf(host) }, normalizeBaseUrl(host), key, first)
        }
    }

    // ───────── 多方案保存 ─────────
    private fun sp(c: Context) = c.getSharedPreferences("llm_prefs", Context.MODE_PRIVATE)

    fun profiles(c: Context): List<ApiProfile> = runCatching {
        val arr = JSONArray(sp(c).getString("api_profiles", "[]"))
        (0 until arr.length()).map { i -> arr.getJSONObject(i).let { ApiProfile(it.optString("name"), it.optString("url"), Shirakawa.LocalCueWord.auth.SecureStore.open(it.optString("key")), it.optString("model")) } }
    }.getOrDefault(emptyList())

    private fun write(c: Context, list: List<ApiProfile>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("name", it.name).put("url", it.baseUrl).put("key", Shirakawa.LocalCueWord.auth.SecureStore.seal(it.apiKey)).put("model", it.model)) }
        sp(c).edit().putString("api_profiles", arr.toString()).apply()
    }

    /** 同名同地址的覆盖，否则追加。 */
    fun save(c: Context, p: ApiProfile) {
        val list = profiles(c).filterNot { it.baseUrl == p.baseUrl && it.name == p.name }
        write(c, list + p)
    }

    fun delete(c: Context, p: ApiProfile) = write(c, profiles(c).filterNot { it == p })
}
