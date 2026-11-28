package Shirakawa.LocalCueWord.llm

import java.io.IOException
import java.net.HttpURLConnection

/** 一次 HTTP GET 的结果。 */
class HttpResult(val code: Int, val body: String, val headers: Map<String, String>)

/** 抽出来是为了测试时能换成假的实现。 */
fun interface HttpFetcher {
    @Throws(IOException::class)
    fun get(url: String, headers: Map<String, String>): HttpResult
}

/** 默认实现：HttpURLConnection，自动跟随重定向；响应体限制 8MB，防止异常响应撑爆内存。 */
object DefaultHttpFetcher : HttpFetcher {
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    override fun get(url: String, headers: Map<String, String>): HttpResult {
        val conn = (java.net.URI(url).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BODY_BYTES) throw IOException("响应体过大")
                }
                out.toString("UTF-8")
            }.orEmpty()
            val respHeaders = HashMap<String, String>()
            conn.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) respHeaders[k.lowercase()] = v.first() }
            return HttpResult(code, body, respHeaders)
        } finally {
            conn.disconnect()
        }
    }
}

/** 一页搜索结果。usedSource 是实际成功的那个源（可能发生了回退）。 */
data class HfSearchPage(
    val models: List<HfModelSummary>,
    val nextUrl: String?,
    val usedSource: HfSource
)

class HfFilesResult(val variants: List<HfGgufVariant>, val usedSource: HfSource)

/**
 * 搜索与列文件。当前源失败时自动改用另一个源重试一次。
 *
 * 隐私：HF 令牌只会发给 huggingface.co，绝不发给镜像站或其他域名。
 *
 * @param authHeader 返回 "Bearer xxx" 或 null
 * @param baseUrlOf 测试时用来把源映射到本地假服务器
 */
class HfClient(
    private val fetcher: HttpFetcher = DefaultHttpFetcher,
    private val authHeader: () -> String? = { null },
    private val baseUrlOf: (HfSource) -> String = { it.baseUrl }
) {
    fun search(
        source: HfSource,
        query: String,
        userTags: List<String>,
        sort: HfSort,
        limit: Int = 20
    ): HfSearchPage = withFallback(source) { src ->
        val url = HfApi.searchUrl(src, query, userTags, sort, limit, baseUrlOf(src))
        fetchPage(url, src)
    }

    /** 翻页：nextUrl 来自上一页。翻页不做回退，因为 nextUrl 已经绑定了具体的源。 */
    fun searchNext(nextUrl: String, source: HfSource): HfSearchPage = fetchPage(nextUrl, source)

    fun listGgufVariants(source: HfSource, repoId: String): HfFilesResult =
        withFallback(source) { src ->
            val url = HfApi.treeUrl(src, repoId, baseUrlOf(src))
            val res = request(url)
            if (res.code != 200) throw IOException(describeHttpError(res.code))
            HfFilesResult(HfApi.groupVariants(HfApi.parseGgufFiles(res.body)), src)
        }

    private fun fetchPage(url: String, src: HfSource): HfSearchPage {
        val res = request(url)
        if (res.code != 200) throw IOException(describeHttpError(res.code))
        return HfSearchPage(
            models = HfApi.parseModels(res.body),
            nextUrl = HfApi.parseNextLink(res.headers["link"]),
            usedSource = src
        )
    }

    private fun request(url: String): HttpResult {
        val headers = HashMap<String, String>()
        headers["User-Agent"] = USER_AGENT
        headers["Accept"] = "application/json"
        if (HfApi.hostOf(url) == "huggingface.co") {
            authHeader()?.let { headers["Authorization"] = it }
        }
        return fetcher.get(url, headers)
    }

    private fun <T> withFallback(source: HfSource, block: (HfSource) -> T): T {
        return try {
            block(source)
        } catch (first: Exception) {
            try {
                block(source.other)
            } catch (second: Exception) {
                // 两个源都失败：报第一个源的原因，更贴近用户的选择
                throw IOException("${source.label}: ${first.message}；${source.other.label}: ${second.message}", first)
            }
        }
    }

    private fun describeHttpError(code: Int): String = when (code) {
        401, 403 -> "没有访问权限（HTTP $code），该仓库可能需要登录或同意协议"
        404 -> "没有找到（HTTP 404）"
        429 -> "请求太频繁（HTTP 429），请稍后再试"
        in 500..599 -> "服务器出错（HTTP $code）"
        else -> "请求失败（HTTP $code）"
    }

    companion object {
        private const val USER_AGENT = "ChuBaichuan-TagAI/1.0 (Android)"
    }
}
