package Shirakawa.LocalCueWord.llm

/**
 * 判断 API 模型有没有“官方联网搜索”，以及怎么打开它。
 * 靠接口地址 / 模型名识别（各家做法不同，OpenAI 兼容接口里没有统一的查询方式）；识别不到就当不支持。
 */
object OfficialSearch {
    private fun host(base: String) = base.lowercase()

    /** 厂商名；null = 不支持官方搜索。 */
    fun provider(baseUrl: String, model: String): String? {
        val h = host(baseUrl); val m = model.lowercase()
        return when {
            "dashscope" in h || "aliyuncs.com" in h -> "通义千问（enable_search）"
            "bigmodel.cn" in h -> "智谱 GLM（web_search 工具）"
            "openrouter.ai" in h -> "OpenRouter（:online）"
            "perplexity.ai" in h -> "Perplexity（Sonar 自带搜索）"
            "api.x.ai" in h -> "xAI Grok（Live Search）"
            "deepseek.com" in h -> "DeepSeek（deepseek_web_search，需 deepseek-flash 等新模型）"
            "openai.com" in h && "search" in m -> "OpenAI（search 模型自带搜索）"
            else -> null
        }
    }

    fun supports(baseUrl: String, model: String): Boolean = provider(baseUrl, model) != null

    /** 要追加到请求体顶层的 JSON 片段（不含花括号），没有就返回 null。 */
    fun extraBody(baseUrl: String, model: String): String? {
        val h = host(baseUrl)
        return when {
            "dashscope" in h || "aliyuncs.com" in h -> "\"enable_search\":true"
            "bigmodel.cn" in h -> "\"tools\":[{\"type\":\"web_search\",\"web_search\":{\"enable\":true}}]"
            "api.x.ai" in h -> "\"search_parameters\":{\"mode\":\"auto\"}"
            // DeepSeek 官方联网：在 tools 里声明 deepseek_web_search（服务端执行，客户端不用处理）。文档没给 Chat Completions 的写法，失败会自动回退
            "deepseek.com" in h -> "\"tools\":[{\"type\":\"deepseek_web_search\"},{\"type\":\"deepseek_read_url\"}]"
            else -> null
        }
    }

    /** 有的服务靠模型名后缀开启（OpenRouter 的 :online）。 */
    fun effectiveModel(baseUrl: String, model: String): String =
        if ("openrouter.ai" in host(baseUrl) && model.isNotBlank() && !model.endsWith(":online")) "$model:online" else model
}
