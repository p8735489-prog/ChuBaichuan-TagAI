package Shirakawa.LocalCueWord.llm

import Shirakawa.LocalCueWord.llm.MiniJson.asList
import Shirakawa.LocalCueWord.llm.MiniJson.asObject
import Shirakawa.LocalCueWord.llm.MiniJson.asString
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI

// ───────────────────────── OpenAI 兼容引擎 ─────────────────────────

/**
 * 调用任何 OpenAI 兼容接口（llama.cpp 的 llama-server、Ollama、LM Studio、各家云端 API 等）。
 * 流式读取 SSE。这是目前对话窗口的默认后端：本机没有集成推理库时，
 * 可以把手机、电脑上跑的 llama-server 当作模型来用。
 *
 * 隐私：API Key 只发给用户填写的这个地址。
 */
class OpenAiCompatEngine(
    private val baseUrl: () -> String,
    private val apiKey: () -> String,
    private val model: () -> String,
    /** 为 true 时请求里带上厂商的官方搜索参数（由界面按“官方搜索”开关与是否支持决定）。 */
    private val officialSearch: () -> Boolean = { false },
    /** 把图片 URI 读成 data:image/jpeg;base64,… ；用于“模型自带视觉”。读不到返回 null。 */
    private val imageData: (String) -> String? = { null }
) : LlmEngine {
    override val name: String get() = "OpenAI 兼容接口"
    override val isAvailable: Boolean get() = baseUrl().isNotBlank()

    override fun load(modelFile: File): Result<Unit> = Result.success(Unit)
    override fun unload() = Unit

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<Unit> = runCatching {
        val url = chatUrl(baseUrl())
        NetPolicy.requireSafeApiUrl(url) // 公网必须 https，防止 Key 明文发出
        // 官方搜索参数各家写法不同；如果服务回 400（不认这些参数），自动去掉后重试一次，不让整个对话失败
        var withOfficial = officialSearch()
        var conn: HttpURLConnection
        while (true) {
            conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 120_000
                instanceFollowRedirects = false // 不跟随跳转，避免 Key 被带到别的服务器
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Accept-Encoding", "identity")
                apiKey().trim().takeIf { it.isNotEmpty() }?.let { setRequestProperty("Authorization", "Bearer $it") }
            }
            conn.outputStream.use { it.write(buildBody(messages, params, withOfficial).toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) break
            val err = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code == 400 && withOfficial) { withOfficial = false; onToken("（这个服务不接受官方搜索参数，本次改为普通回答）\n\n"); continue }
            throw IOException(describeError(code, err))
        }
        try {
            var thinking = false
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    if (isCancelled()) break
                    val line = reader.readLine() ?: break
                    val token = parseSseLine(line) ?: continue
                    if (token == DONE) break
                    if (token.startsWith(REASON)) {
                        // 推理模型（DeepSeek 等）先流出 reasoning_content，content 为空；不显示就会一直空白
                        if (!thinking) { thinking = true; onToken("💭 ") }
                        onToken(token.removePrefix(REASON))
                    } else if (token.isNotEmpty()) {
                        if (thinking) { thinking = false; onToken(THINK_END) }
                        onToken(token)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val DONE = "\u0000DONE"
        private const val REASON = "\u0001"
        /** 思考内容与正文的分隔（不可见字符，思考文字里的空行不会误判）。 */
        const val THINK_END = "\u2063"

        /** 用户可能填 http://host:8080、http://host:8080/v1 或完整的 /chat/completions。 */
        fun chatUrl(base: String): String {
            val b = base.trim().trimEnd('/')
            return when {
                b.endsWith("/chat/completions") -> b
                b.endsWith("/v1") -> "$b/chat/completions"
                else -> "$b/v1/chat/completions"
            }
        }

        fun modelsUrl(base: String): String {
            val b = base.trim().trimEnd('/')
            return when {
                b.endsWith("/chat/completions") -> b.removeSuffix("/chat/completions").trimEnd('/') + "/models"
                b.endsWith("/v1") -> "$b/models"
                else -> "$b/v1/models"
            }
        }

        /** 读取后端有哪些模型（OpenAI 的 /v1/models，Ollama、llama-server、LM Studio 都支持）。在后台线程调用。 */
        fun listModels(baseUrl: String, apiKey: String): Result<List<String>> = runCatching {
            if (baseUrl.isBlank()) throw IOException("还没有填写接口地址")
            NetPolicy.requireSafeApiUrl(modelsUrl(baseUrl))
            val conn = (URI(modelsUrl(baseUrl)).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                apiKey.trim().takeIf { it.isNotEmpty() }?.let { setRequestProperty("Authorization", "Bearer $it") }
            }
            try {
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException(describeError(code, body))
                val data = MiniJson.parse(body).asObject()?.get("data").asList() ?: throw IOException("接口返回的格式不对")
                data.mapNotNull { it.asObject()?.get("id").asString()?.takeIf { id -> id.isNotBlank() } }.distinct().sorted()
            } finally {
                conn.disconnect()
            }
        }

        fun jsonString(s: String): String {
            val sb = StringBuilder("\"")
            for (c in s) {
                when {
                    c == '"' -> sb.append("\\\"")
                    c == '\\' -> sb.append("\\\\")
                    c == '\n' -> sb.append("\\n")
                    c == '\r' -> sb.append("\\r")
                    c == '\t' -> sb.append("\\t")
                    c < ' ' -> sb.append(String.format("\\u%04x", c.code))
                    else -> sb.append(c)
                }
            }
            return sb.append('"').toString()
        }

        fun roleName(r: ChatRole) = when (r) {
            ChatRole.SYSTEM -> "system"
            ChatRole.USER -> "user"
            ChatRole.ASSISTANT -> "assistant"
        }

        fun buildBodyFor(modelName: String, messages: List<ChatMessage>, params: GenerationParams, imageData: (String) -> String? = { null }): String {
            val msgs = messages.joinToString(",") { m ->
                // 用户选了“模型自带视觉”：把图片作为 image_url 一并发给（支持视觉的）模型
                val img = if (m.attachImage && m.imageUri != null) imageData(m.imageUri) else null
                val content = if (img != null)
                    "[{\"type\":\"text\",\"text\":${jsonString(m.content)}},{\"type\":\"image_url\",\"image_url\":{\"url\":${jsonString(img)}}}]"
                else jsonString(m.content)
                """{"role":"${roleName(m.role)}","content":$content}"""
            }
            val sb = StringBuilder("{")
            if (modelName.isNotBlank()) sb.append("\"model\":").append(jsonString(modelName)).append(',')
            sb.append("\"messages\":[").append(msgs).append("],")
            sb.append("\"stream\":true,")
            sb.append("\"max_tokens\":").append(params.maxTokens).append(',')
            sb.append("\"temperature\":").append(params.temperature).append(',')
            sb.append("\"top_p\":").append(params.topP)
            if (params.stop.isNotEmpty()) {
                sb.append(",\"stop\":[").append(params.stop.joinToString(",") { jsonString(it) }).append(']')
            }
            return sb.append('}').toString()
        }

        /** 返回 null=忽略这一行；DONE=结束；否则是增量文字。 */
        fun parseSseLine(line: String): String? {
            if (!line.startsWith("data:")) return null
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty()) return null
            if (data == "[DONE]") return DONE
            val obj = runCatching { MiniJson.parse(data).asObject() }.getOrNull() ?: return null
            val err = obj["error"].asObject()
            if (err != null) throw IOException(err["message"].asString() ?: "接口返回错误")
            val choice = obj["choices"].asList()?.firstOrNull().asObject() ?: return null
            val delta = choice["delta"].asObject()
            val content = delta?.get("content").asString()
            if (!content.isNullOrEmpty()) return content
            val reasoning = delta?.get("reasoning_content").asString() ?: delta?.get("reasoning").asString()
            return if (!reasoning.isNullOrEmpty()) REASON + reasoning else content
        }

        fun describeError(code: Int, body: String): String {
            val detail = runCatching {
                MiniJson.parse(body).asObject()?.get("error").let { it.asObject()?.get("message").asString() ?: it.asString() }
            }.getOrNull()?.take(200)
            val base = when (code) {
                401, 403 -> "API Key 不对或没有权限（HTTP $code）"
                404 -> "接口地址不对（HTTP 404），请检查是否需要加 /v1"
                429 -> "请求太频繁或额度用完（HTTP 429）"
                in 500..599 -> "服务端出错（HTTP $code）"
                else -> "请求失败（HTTP $code）"
            }
            return if (detail.isNullOrBlank()) base else "$base：$detail"
        }
    }

    private fun buildBody(messages: List<ChatMessage>, params: GenerationParams, official: Boolean): String {
        if (!official) return buildBodyFor(model(), messages, params, imageData)
        val base = baseUrl()
        val body = buildBodyFor(OfficialSearch.effectiveModel(base, model()), messages, params, imageData)
        val extra = OfficialSearch.extraBody(base, model()) ?: return body
        return body.dropLast(1) + "," + extra + "}"
    }
}

// ───────────────────────── ReAct 解析 ─────────────────────────

sealed class ReActStep {
    /** 模型给出了最终回答。 */
    class Final(val thought: String, val answer: String) : ReActStep()

    /** 模型要调用工具。args 是原始 JSON 文本。 */
    class Call(val thought: String, val tool: String, val args: String) : ReActStep()

    /** 没按格式写：当作直接回答。 */
    class Plain(val text: String) : ReActStep()
}

object ReActParser {
    private val FINAL = Regex("(?:Final Answer|最终回答)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
    private val ACTION = Regex("(?:Action|动作)\\s*[:：]\\s*([A-Za-z_][A-Za-z0-9_]*)")
    private val INPUT = Regex("(?:Action Input|动作输入)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
    private val THOUGHT = Regex("^\\s*(?:Thought|思考)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)

    fun parse(raw: String): ReActStep {
        // 模型有时会自己编出 Observation，截掉
        val text = raw.substringBefore("\nObservation:").substringBefore("\n观察:").trim()
        val action = ACTION.find(text)
        val final = FINAL.find(text)

        // 同时出现时，谁在前面听谁的：先 Action 就是调用
        if (action != null && (final == null || action.range.first < final.range.first)) {
            val thought = text.substring(0, action.range.first).replace(THOUGHT, "").trim()
            val afterAction = text.substring(action.range.last + 1)
            val inputMatch = INPUT.find(afterAction)
            val args = if (inputMatch != null) extractJsonObject(afterAction.substring(inputMatch.range.last + 1)) else "{}"
            return ReActStep.Call(thought, action.groupValues[1], args)
        }
        if (final != null) {
            val thought = text.substring(0, final.range.first).replace(THOUGHT, "").trim()
            return ReActStep.Final(thought, text.substring(final.range.last + 1).trim())
        }
        return ReActStep.Plain(text.replace(THOUGHT, "").trim())
    }

    /** 取第一个配平的 {...}；找不到返回 "{}"。会跳过字符串里的括号。 */
    fun extractJsonObject(s: String): String {
        val start = s.indexOf('{')
        if (start < 0) return "{}"
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until s.length) {
            val c = s[i]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return s.substring(start, i + 1) }
            }
        }
        return "{}"
    }
}

// ───────────────────────── 工具与智能体循环 ─────────────────────────

/** 智能体能调用的工具。只做读取，不改任何东西。 */
interface AgentTool {
    val name: String
    /** 写进提示词里的说明，包含参数。 */
    val description: String
    /** 在后台线程调用，返回给模型看的文字。抛异常会被转成错误观察。 */
    fun run(args: Map<String, Any?>): String
}

interface AgentSink {
    /** 模型正在输出（流式，整段原文）。 */
    fun onModelText(text: String)
    /** 一个完整的步骤：思考 / 动作 / 工具结果 / 最终回答。 */
    fun onStep(kind: ChatKind, title: String, content: String, isError: Boolean)
}

class AgentRunner(
    private val engine: LlmEngine,
    private val tools: List<AgentTool>,
    private val params: GenerationParams,
    private val maxSteps: Int = 5
) {
    fun run(conversation: List<ChatMessage>, sink: AgentSink, isCancelled: () -> Boolean) {
        val msgs = ArrayList<ChatMessage>()
        msgs += ChatMessage(0L, ChatRole.SYSTEM, systemPrompt(tools))
        msgs += conversation
        val callParams = params.copy(stop = (params.stop + "Observation:").distinct(), maxTokens = maxOf(params.maxTokens, 768))

        for (step in 1..maxSteps) {
            if (isCancelled()) return
            val sb = StringBuilder()
            var lastPush = 0L
            val result = engine.generate(
                msgs, callParams,
                onToken = {
                    sb.append(it)
                    val now = System.currentTimeMillis()
                    if (now - lastPush >= 60) { lastPush = now; sink.onModelText(sb.toString()) }
                },
                isCancelled = isCancelled
            )
            val failure = result.exceptionOrNull()
            if (failure != null && sb.isEmpty()) {
                sink.onStep(ChatKind.FINAL, "", failure.message ?: "生成失败", true)
                return
            }
            if (isCancelled()) {
                if (sb.isNotEmpty()) sink.onStep(ChatKind.FINAL, "", sb.toString().trim(), false)
                return
            }
            val raw = sb.toString()
            when (val parsed = ReActParser.parse(raw)) {
                is ReActStep.Final -> {
                    if (parsed.thought.isNotEmpty()) sink.onStep(ChatKind.THOUGHT, "", parsed.thought, false)
                    sink.onStep(ChatKind.FINAL, "", parsed.answer.ifEmpty { "（模型没有给出回答）" }, false)
                    return
                }
                is ReActStep.Plain -> {
                    sink.onStep(ChatKind.FINAL, "", parsed.text.ifEmpty { "（模型没有给出回答）" }, false)
                    return
                }
                is ReActStep.Call -> {
                    if (parsed.thought.isNotEmpty()) sink.onStep(ChatKind.THOUGHT, "", parsed.thought, false)
                    sink.onStep(ChatKind.ACTION, parsed.tool, parsed.args, false)
                    val (obs, isErr) = callTool(parsed)
                    sink.onStep(ChatKind.OBSERVATION, parsed.tool, obs, isErr)
                    msgs += ChatMessage(0L, ChatRole.ASSISTANT, raw.trim())
                    msgs += ChatMessage(0L, ChatRole.USER, "Observation: $obs")
                }
            }
        }
        sink.onStep(ChatKind.FINAL, "", "已经查了 $maxSteps 轮还没有结论，先停下了。可以把问题说得更具体一些再试。", true)
    }

    private fun callTool(call: ReActStep.Call): Pair<String, Boolean> {
        val tool = tools.firstOrNull { it.name == call.tool }
            ?: return "没有这个工具：${call.tool}。可用工具：${tools.joinToString { it.name }}" to true
        val args = runCatching { MiniJson.parse(call.args).asObject() }.getOrNull()
            ?: return "Action Input 不是合法的 JSON 对象" to true
        return try {
            tool.run(args).take(MAX_OBSERVATION) to false
        } catch (e: Exception) {
            "工具执行失败：${e.message ?: e.javaClass.simpleName}" to true
        }
    }

    companion object {
        const val MAX_OBSERVATION = 3000

        fun systemPrompt(tools: List<AgentTool>): String = buildString {
            append("你是楚白川里的助手，帮用户找 GGUF 模型、管理本地模型、反推图片的 tag、查询当前时间。用中文回答。\n")
            append("你可以使用下面的工具（都是只读的）：\n")
            tools.forEach { append("- ").append(it.name).append(": ").append(it.description).append('\n') }
            append("\n需要查询时，严格按这个格式输出，写完 Action Input 就停止，等待 Observation：\n")
            append("Thought: 你的思考\nAction: 工具名\nAction Input: {\"参数\": \"值\"}\n\n")
            append("拿到足够信息后，按这个格式给出回答：\n")
            append("Thought: 我已经知道答案了\nFinal Answer: 给用户的回答\n\n")
            append("不需要工具的闲聊，直接用 Final Answer 回答。不要编造 Observation，不要编造模型名，只引用工具返回的内容。")
        }
    }
}

// ───────────────────────── 内置只读工具 ─────────────────────────

/** 按标签/关键词搜索 Hugging Face 上的 GGUF 模型。 */
class SearchModelsTool(
    private val client: HfClient,
    private val source: () -> HfSource
) : AgentTool {
    override val name = "search_models"
    override val description =
        "搜索 GGUF 模型。参数 {\"tags\": [\"标签\"], \"query\": \"关键词\", \"sort\": \"downloads|likes|recent\"}，都可省略。" +
            "常用标签：text-generation、conversational、image-text-to-text、qwen、llama、chinese"

    override fun run(args: Map<String, Any?>): String {
        val tags = (args["tags"].asList()?.mapNotNull { it.asString() } ?: emptyList()) +
            (args["tags"].asString()?.let { HfApi.parseTagInput(it) } ?: emptyList())
        val query = args["query"].asString().orEmpty().trim()
        val sort = when (args["sort"].asString()) {
            "likes" -> HfSort.LIKES
            "recent" -> HfSort.RECENT
            else -> HfSort.DOWNLOADS
        }
        val page = client.search(source(), query, tags.take(5), sort, 8)
        if (page.models.isEmpty()) return "没有找到匹配的 GGUF 模型。可以换个标签或关键词。"
        return page.models.joinToString("\n") {
            "${it.id}（下载 ${it.downloads}，赞 ${it.likes}${if (it.gated) "，需登录" else ""}）标签：${it.shownTags.joinToString()}"
        }
    }
}

/** 列出某个仓库里有哪些量化版本以及大小。 */
class ListModelFilesTool(
    private val client: HfClient,
    private val source: () -> HfSource
) : AgentTool {
    override val name = "list_model_files"
    override val description = "列出一个仓库的 GGUF 文件和大小。参数 {\"repo\": \"作者/仓库名\"}"

    override fun run(args: Map<String, Any?>): String {
        val repo = args["repo"].asString()?.trim().orEmpty()
        require(HfApi.isValidRepoId(repo)) { "repo 必须是 作者/仓库名 的形式" }
        val res = client.listGgufVariants(source(), repo)
        if (res.variants.isEmpty()) return "这个仓库里没有 GGUF 文件。"
        return res.variants.joinToString("\n") {
            "${it.label}  ${GgufDownloader.formatBytes(it.totalBytes)}${if (it.isSharded) "（${it.files.size} 个分片）" else ""}"
        }
    }
}

/** 列出已经下载或导入的模型。 */
class ListLocalModelsTool(private val library: GgufLibrary) : AgentTool {
    override val name = "list_local_models"
    override val description = "列出手机上已有的 GGUF 模型。无参数，Action Input 写 {}"

    override fun run(args: Map<String, Any?>): String {
        val models = library.list().filter { it.isLoadable }
        if (models.isEmpty()) return "本地还没有模型。"
        return models.joinToString("\n") {
            "${it.name}  ${GgufDownloader.formatBytes(it.sizeBytes)}  ${if (it.repoId.isEmpty()) "手动导入" else it.repoId}"
        }
    }
}
