package Shirakawa.LocalCueWord.llm

import Shirakawa.LocalCueWord.llm.MiniJson.asList
import Shirakawa.LocalCueWord.llm.MiniJson.asObject
import Shirakawa.LocalCueWord.llm.MiniJson.asString
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 支持的联网搜索服务（与 PocketPal 一致）。用户自己填 API Key。 */
enum class SearchProvider(val id: String, val label: String) {
    TAVILY("tavily", "Tavily"),
    BRAVE("brave", "Brave"),
    EXA("exa", "Exa"),
    FIRECRAWL("firecrawl", "Firecrawl"),
    YOU("you", "You.com");

    companion object {
        fun fromId(id: String) = values().firstOrNull { it.id == id } ?: TAVILY
    }
}

data class SearchHit(val title: String, val url: String, val snippet: String)

/** 纯 Kotlin 实现，不依赖 Android，在后台线程调用。 */
object WebSearch {
    private const val TIMEOUT = 15000

    fun search(p: SearchProvider, key: String, query: String, count: Int): List<SearchHit> {
        require(key.isNotBlank()) { "未填写 ${p.label} 的 API Key" }
        val q = query.trim().take(400)
        val n = count.coerceIn(1, 10)
        val enc = URLEncoder.encode(q, "UTF-8")
        val json = when (p) {
            SearchProvider.TAVILY -> post("https://api.tavily.com/search", null,
                """{"api_key":${s(key)},"query":${s(q)},"max_results":$n}""")
            SearchProvider.EXA -> post("https://api.exa.ai/search", mapOf("x-api-key" to key),
                """{"query":${s(q)},"numResults":$n,"contents":{"text":{"maxCharacters":600}}}""")
            SearchProvider.FIRECRAWL -> post("https://api.firecrawl.dev/v1/search", mapOf("Authorization" to "Bearer $key"),
                """{"query":${s(q)},"limit":$n}""")
            SearchProvider.BRAVE -> get("https://api.search.brave.com/res/v1/web/search?q=$enc&count=$n",
                mapOf("X-Subscription-Token" to key, "Accept" to "application/json"))
            SearchProvider.YOU -> get("https://api.ydc-index.io/search?query=$enc", mapOf("X-API-Key" to key))
        }
        val root = MiniJson.parse(json).asObject() ?: return emptyList()
        val items: List<Any?> = when (p) {
            SearchProvider.TAVILY, SearchProvider.EXA -> root["results"].asList()
            SearchProvider.FIRECRAWL -> root["data"].asList()
            SearchProvider.BRAVE -> root["web"].asObject()?.get("results").asList()
            SearchProvider.YOU -> root["hits"].asList() ?: root["results"].asObject()?.get("web").asList()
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

    private fun call(url: String, method: String, headers: Map<String, String>?, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = TIMEOUT; c.readTimeout = TIMEOUT
            c.setRequestProperty("Accept", "application/json")
            headers?.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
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
