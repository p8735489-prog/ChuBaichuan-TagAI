package Shirakawa.LocalCueWord.llm

import Shirakawa.LocalCueWord.llm.MiniJson.asList
import Shirakawa.LocalCueWord.llm.MiniJson.asObject
import Shirakawa.LocalCueWord.llm.MiniJson.asString
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 支持的联网搜索服务（与 PocketPal 一致）。用户自己填 API Key。 */
enum class SearchProvider(val id: String, val label: String, val needsKey: Boolean = true) {
    /** 免 Key：抓 cn.bing.com 的网页结果（国内可直接访问，默认）。 */
    BING("bing", "Bing", false),
    /** 免 Key：抓 DuckDuckGo 的网页版结果（国内多半连不上）。 */
    DDG("ddg", "DuckDuckGo", false),
    /** Key 可留空：留空时走 You.com 官方免费 MCP 端点（无需注册）；填了 Key 就用 REST 接口。 */
    YOU("you", "You.com", false),
    TAVILY("tavily", "Tavily"),
    BRAVE("brave", "Brave"),
    EXA("exa", "Exa"),
    FIRECRAWL("firecrawl", "Firecrawl");

    companion object {
        fun fromId(id: String) = values().firstOrNull { it.id == id } ?: BING
    }
}

data class SearchHit(val title: String, val url: String, val snippet: String)

/** 纯 Kotlin 实现，不依赖 Android，在后台线程调用。 */
object WebSearch {
    private const val TIMEOUT = 15000

    fun search(p: SearchProvider, key: String, query: String, count: Int): List<SearchHit> {
        require(!p.needsKey || key.isNotBlank()) { "未填写 ${p.label} 的 API Key" }
        val q = query.trim().take(400)
        val n = count.coerceIn(1, 10)
        val enc = URLEncoder.encode(q, "UTF-8")
        if (p == SearchProvider.BING) return bing(q, n)
        if (p == SearchProvider.DDG) return duckDuckGo(q, n)
        if (p == SearchProvider.YOU && key.isBlank()) return youFree(q, n)
        val json = when (p) {
            SearchProvider.TAVILY -> post("https://api.tavily.com/search", null,
                """{"api_key":${s(key)},"query":${s(q)},"max_results":$n}""")
            SearchProvider.EXA -> post("https://api.exa.ai/search", mapOf("x-api-key" to key),
                """{"query":${s(q)},"numResults":$n,"contents":{"text":{"maxCharacters":600}}}""")
            SearchProvider.FIRECRAWL -> post("https://api.firecrawl.dev/v1/search", mapOf("Authorization" to "Bearer $key"),
                """{"query":${s(q)},"limit":$n}""")
            SearchProvider.BRAVE -> get("https://api.search.brave.com/res/v1/web/search?q=$enc&count=$n",
                mapOf("X-Subscription-Token" to key, "Accept" to "application/json"))
            SearchProvider.YOU -> get("https://ydc-index.io/v1/search?query=$enc&count=$n", mapOf("X-API-Key" to key))
            SearchProvider.DDG, SearchProvider.BING -> ""
        }
        val root = MiniJson.parse(json).asObject() ?: return emptyList()
        val items: List<Any?> = when (p) {
            SearchProvider.TAVILY, SearchProvider.EXA -> root["results"].asList()
            SearchProvider.FIRECRAWL -> root["data"].asList()
            SearchProvider.BRAVE -> root["web"].asObject()?.get("results").asList()
            SearchProvider.YOU -> root["results"].asObject()?.get("web").asList() ?: root["hits"].asList()
            SearchProvider.DDG, SearchProvider.BING -> null
        } ?: emptyList()
        return items.mapNotNull { it.asObject() }.map { o ->
            SearchHit(
                title = (o["title"].asString() ?: "").trim(),
                url = (o["url"].asString() ?: "").trim(),
                snippet = (o["content"].asString() ?: o["text"].asString() ?: o["description"].asString()
                    ?: o["snippet"].asString() ?: (o["snippets"].asList()?.firstOrNull().asString()) ?: "").trim().take(500)
            )
        }.filter { it.url.isNotEmpty() }.take(n)
    }

    /** 拼成给模型看的参考资料。 */
    fun toContext(hits: List<SearchHit>): String = hits.withIndex().joinToString("\n") { (i, h) ->
        "[${i + 1}] ${h.title}\n${h.url}\n${h.snippet}"
    }

    // ── Bing（免 Key）：解析 cn.bing.com 网页结果 ──
    private fun bing(q: String, n: Int): List<SearchHit> {
        val url = "https://cn.bing.com/search?q=" + URLEncoder.encode(q, "UTF-8") + "&count=" + (n + 3) + "&setlang=zh-Hans&ensearch=0"
        val c = URL(url).openConnection() as HttpURLConnection
        val html = try {
            c.connectTimeout = TIMEOUT; c.readTimeout = TIMEOUT
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            check(c.responseCode in 200..299) { "搜索服务返回 HTTP ${c.responseCode}" }
            c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { c.disconnect() }
        val item = Regex("<li class=\"b_algo\".*?</li>", RegexOption.DOT_MATCHES_ALL)
        val link = Regex("<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
        val snip = Regex("<p[^>]*>(.*?)</p>", RegexOption.DOT_MATCHES_ALL)
        return item.findAll(html).mapNotNull { m ->
            val block = m.value
            val l = link.find(block) ?: return@mapNotNull null
            var href = l.groupValues[1].replace("&amp;", "&")
            // 新版 Bing 的链接是 /ck/a?...&u=a1<base64url 的真实地址>
            Regex("[?&]u=a1([A-Za-z0-9_\\-]+)").find(href)?.let { u ->
                runCatching { href = String(android.util.Base64.decode(u.groupValues[1], android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING), Charsets.UTF_8) }
            }
            if (!href.startsWith("http")) return@mapNotNull null
            SearchHit(clean(l.groupValues[2]), href, snip.find(block)?.let { clean(it.groupValues[1]) }.orEmpty().take(500))
        }.take(n).toList()
    }

    // ── DuckDuckGo（免 Key）：解析网页版结果 ──
    private fun duckDuckGo(q: String, n: Int): List<SearchHit> {
        val html = call("https://html.duckduckgo.com/html/", "POST", mapOf("User-Agent" to "Mozilla/5.0 (Android) CueWord"),
            "q=" + URLEncoder.encode(q, "UTF-8"), "application/x-www-form-urlencoded")
        val link = Regex("<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
        val snip = Regex("<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
        val snippets = snip.findAll(html).map { clean(it.groupValues[1]) }.toList()
        return link.findAll(html).mapIndexed { i, m ->
            var url = m.groupValues[1].replace("&amp;", "&")
            // 结果链接是 //duckduckgo.com/l/?uddg=<编码后的真实地址>
            Regex("uddg=([^&]+)").find(url)?.let { url = java.net.URLDecoder.decode(it.groupValues[1], "UTF-8") }
            SearchHit(clean(m.groupValues[2]), url, snippets.getOrElse(i) { "" }.take(500))
        }.filter { it.url.startsWith("http") }.take(n).toList()
    }

    private fun clean(s: String) = s.replace(Regex("<[^>]+>"), "").replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").trim()
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replace("&lt;", "<").replace("&gt;", ">")
        .replace(Regex("\\s+"), " ").trim()

    // ── You.com 免费 MCP 端点（官方文档：无需 API Key，工具名 you-search）──
    private fun youFree(q: String, n: Int): List<SearchHit> {
        val url = "https://api.you.com/mcp/free"
        val hdr = mutableMapOf("Accept" to "application/json, text/event-stream")
        val init = mcp(url, hdr, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"CueWord\",\"version\":\"1\"}}}")
        init.second?.let { hdr["Mcp-Session-Id"] = it }
        runCatching { mcp(url, hdr, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}") }
        val res = mcp(url, hdr, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"you-search\",\"arguments\":{\"query\":" + s(q) + "}}}").first
        val root = MiniJson.parse(res).asObject() ?: return emptyList()
        val text = root["result"].asObject()?.get("content").asList()?.mapNotNull { it.asObject()?.get("text").asString() }?.joinToString("\n").orEmpty()
        if (text.isBlank()) return emptyList()
        // 返回的是整段文字：能解析成 JSON 就按结果项处理，否则整段当一条资料
        val parsed = runCatching { MiniJson.parse(text) }.getOrNull()
        val list = parsed.asList() ?: parsed.asObject()?.get("results").asObject()?.get("web").asList() ?: parsed.asObject()?.get("results").asList()
        if (list != null) return list.mapNotNull { it.asObject() }.map {
            SearchHit((it["title"].asString() ?: "").trim(), (it["url"].asString() ?: "").trim(),
                (it["description"].asString() ?: it["snippets"].asList()?.firstOrNull().asString() ?: "").trim().take(500))
        }.filter { it.url.isNotEmpty() }.take(n)
        return listOf(SearchHit("You.com", "https://you.com", text.take(2500)))
    }

    /** 发一次 MCP(JSON-RPC over HTTP)请求；返回（JSON 文本, 会话 id）。服务端可能回 SSE，这里取 data: 行。 */
    private fun mcp(url: String, headers: Map<String, String>, body: String): Pair<String, String?> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = TIMEOUT; c.readTimeout = TIMEOUT; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val raw = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) error("You.com 免费端点返回 HTTP $code ${raw.take(120)}")
            val json = if (raw.trimStart().startsWith("{")) raw
                else raw.lines().filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }.lastOrNull { it.startsWith("{") } ?: "{}"
            return json to c.getHeaderField("Mcp-Session-Id")
        } finally { c.disconnect() }
    }

    private fun s(v: String): String = buildString {
        append('"')
        for (c in v) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (c < ' ') append(String.format("\\u%04x", c.code)) else append(c)
        }
        append('"')
    }

    private fun post(url: String, headers: Map<String, String>?, body: String) = call(url, "POST", headers, body)
    private fun get(url: String, headers: Map<String, String>?) = call(url, "GET", headers, null)

    private fun call(url: String, method: String, headers: Map<String, String>?, body: String?, contentType: String = "application/json"): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = TIMEOUT; c.readTimeout = TIMEOUT
            c.setRequestProperty("Accept", "application/json")
            headers?.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", contentType)
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) error("搜索服务返回 HTTP $code ${text.take(120)}")
            return text
        } finally { c.disconnect() }
    }
}

/** 能把最近一次结果以结构化形式交给界面（点开工具卡片查看每条来源）。 */
interface HitsProvider { val lastHits: List<SearchHit> }

/** 供 AI 调用的联网搜索工具。 */
class WebSearchTool(
    private val provider: () -> SearchProvider,
    private val key: (SearchProvider) -> String,
    private val count: () -> Int
) : AgentTool, HitsProvider {
    override val name = "web_search"
    override val description = "联网搜索。参数 {\"query\": \"关键词\"}。query 只写你从用户话里提炼出的核心关键词，去掉“请搜索”“帮我查”这类指令性的话，不要照抄整句话；回答里引用搜索结果的地方，在句子后面标注来源编号，如 [1]、[2]（对应返回结果里的 [n]）"
    @Volatile override var lastHits: List<SearchHit> = emptyList()

    override fun run(args: Map<String, Any?>): String {
        val q = args["query"].asString()?.trim().orEmpty()
        require(q.isNotEmpty()) { "缺少 query" }
        val p = provider()
        val hits = WebSearch.search(p, key(p), q, count())
        lastHits = hits
        if (hits.isEmpty()) return "没有搜到结果。"
        return WebSearch.toContext(hits)
    }
}


/** 图片搜索（Bing 图片网页版，免 Key；国内可直接访问 cn.bing.com）。返回图片直链，界面里会直接显示。 */
object ImageSearch {
    fun search(q: String, n: Int): List<SearchHit> {
        val url = "https://cn.bing.com/images/async?q=" + URLEncoder.encode(q, "UTF-8") + "&first=0&count=" + (n * 3).coerceIn(6, 30) + "&mmasync=1&adlt=moderate"
        val c = URL(url).openConnection() as HttpURLConnection
        val html = try {
            c.connectTimeout = 15000; c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            check(c.responseCode in 200..299) { "图片搜索返回 HTTP ${c.responseCode}" }
            c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { c.disconnect() }
        val text = html.replace("&quot;", "\"").replace("&amp;", "&")
        val murl = Regex("\"murl\":\"(https?://[^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()
        val titles = Regex("\"t\":\"([^\"]*)\"").findAll(text).map { it.groupValues[1] }.toList()
        val purl = Regex("\"purl\":\"(https?://[^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()
        return murl.distinct().take(n).mapIndexed { i, u -> SearchHit(titles.getOrNull(i).orEmpty().ifBlank { q }, u, purl.getOrNull(i).orEmpty()) }
    }
}

/** 供 AI 调用的图片搜索：AI 拿到图片地址后，用 Markdown 图片语法发给用户看。 */
class ImageSearchTool(private val count: () -> Int) : AgentTool, HitsProvider {
    override val name = "image_search"
    override val description = "找图片给用户看。参数 {\"query\": \"关键词\"}。拿到结果后，挑 1~4 张，用 Markdown 图片 ![简短描述](图片地址) 放进回答里，用户就能直接看到"
    @Volatile override var lastHits: List<SearchHit> = emptyList()

    override fun run(args: Map<String, Any?>): String {
        val q = args["query"].asString()?.trim().orEmpty()
        require(q.isNotEmpty()) { "缺少 query" }
        val hits = ImageSearch.search(q, count().coerceIn(3, 8))
        lastHits = hits
        if (hits.isEmpty()) return "没有找到图片。"
        return hits.withIndex().joinToString("\n") { (i, h) -> "[${i + 1}] ${h.title}\n图片地址：${h.url}" }
    }
}
