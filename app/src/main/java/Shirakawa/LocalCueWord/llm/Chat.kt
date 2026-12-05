package Shirakawa.LocalCueWord.llm

import Shirakawa.LocalCueWord.llm.MiniJson.asObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ChatRole { SYSTEM, USER, ASSISTANT }

/** 消息的展示类型：智能体模式下，思考/动作/工具结果会显示成卡片。 */
enum class ChatKind { TEXT, THOUGHT, ACTION, OBSERVATION, FINAL, TOOL }

/** 对话里 AI 调用一次工具（搜索、反推、查历史…）的状态。 */
enum class ToolState { RUNNING, DONE, ERROR }

/** 一次工具调用请求：名字 + JSON 参数文本。 */
data class ToolCall(val name: String, val argsJson: String = "{}")

data class ChatMessage(
    val id: Long,
    val role: ChatRole,
    val content: String,
    val isError: Boolean = false,
    val kind: ChatKind = ChatKind.TEXT,
    /** 卡片标题，如工具名。 */
    val title: String = "",
    /** 界面上显示的文字；为空则显示 content（发给模型的文字可能带有识别出的标签、搜索资料等，不必让用户看到）。 */
    val displayText: String? = null,
    /** 随消息发送的图片（content:// 或 file:// 的 URI 字符串），在气泡里显示缩略图。 */
    val imageUri: String? = null,
    /** kind == TOOL 时：调用参数（JSON 文本）、状态、搜索类工具的结构化结果（点开查看）。content 存工具返回的文字。 */
    val toolArgs: String = "",
    val toolState: ToolState = ToolState.DONE,
    val hits: List<SearchHit> = emptyList(),
    /** true = 这张图要直接发给模型（模型自带视觉），而不是先用反推模型识别。 */
    val attachImage: Boolean = false,
    /** 助手回复的生成统计（首字耗时、速度），显示在回复下方。 */
    val stats: String = ""
)

data class GenerationParams(
    val maxTokens: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val stop: List<String> = emptyList()
)

/**
 * 本地推理引擎接口。接入 llama.cpp 等引擎时，只需要实现这个接口，
 * 然后设置 [LlmEngineHolder.engine]，对话窗口和模型库都不用改。
 *
 * 所有方法都会在后台线程调用，实现里可以阻塞。
 * 聊天模板由引擎按 GGUF 文件内置的模板处理，这里只传角色和内容。
 */
interface LlmEngine {
    /** 引擎名，显示在界面上。 */
    val name: String

    /** false 表示这个构建里还没有集成推理库，界面会给出明确提示。 */
    val isAvailable: Boolean

    fun load(modelFile: File): Result<Unit>

    /** 流式生成：每产出一段文字调用一次 onToken；isCancelled 返回 true 时应尽快停止。 */
    fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<Unit>

    fun unload()

    /** 最近一次生成的性能摘要（本地引擎提供，如“提示 12.3 t/s · 生成 8.1 t/s”），没有就返回 null。 */
    fun runSummary(): String? = null
}

/** 还没有集成推理库时使用的占位引擎。 */
object UnavailableLlmEngine : LlmEngine {
    override val name: String = "未集成"
    override val isAvailable: Boolean = false
    private const val MESSAGE = "本地推理引擎不可用。"
    override fun load(modelFile: File): Result<Unit> = Result.failure(IllegalStateException(MESSAGE))
    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<Unit> = Result.failure(IllegalStateException(MESSAGE))
    override fun unload() = Unit
}

object LlmEngineHolder {
    @Volatile
    var engine: LlmEngine = UnavailableLlmEngine
}

data class ChatState(
    val messages: List<ChatMessage> = emptyList(),
    val isGenerating: Boolean = false,
    val isLoadingModel: Boolean = false,
    val loadedModelName: String? = null,
    /** 给用户看的提示（如加载失败的原因），null 表示没有。 */
    val notice: String? = null
)

/**
 * 对话控制器：维护消息列表，在单个后台线程上串行执行“加载模型”和“生成回复”。
 *
 * onChange 会在后台线程回调；界面层需要自己切回主线程。
 * 回调不会在持有内部锁时执行，所以回调里可以安全地再调用本类的方法。
 */
class ChatController(
    private val engineProvider: () -> LlmEngine = { LlmEngineHolder.engine },
    /** 每次发送时读取，用户在界面里切换提示词后立即生效。 */
    private val systemPrompt: () -> String = { DEFAULT_SYSTEM_PROMPT },
    /** 记住最近多少条消息（用户可在【模型】页调整）。 */
    private val maxHistory: () -> Int = { 24 },
    private val params: GenerationParams = GenerationParams(),
    private val publishIntervalMs: Long = 50L,
    /** 非空时进入智能体模式：模型按 ReAct 格式调用这些只读工具。 */
    private val agentTools: List<AgentTool> = emptyList(),
    private val maxAgentSteps: Int = 5,
    /** 返回 false 时即使有工具也走普通对话（真实小模型不适合 ReAct）。 */
    private val agentEnabled: () -> Boolean = { true },
    /** 当前允许 AI 调用的工具（每次发送时重新取，所以开关随时生效）。模型输出 [[tool: 名字 {参数}]] 即调用。 */
    private val chatTools: () -> List<AgentTool> = { emptyList() },
    private val onChange: (ChatState) -> Unit
) {
    private val lock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "chat-worker").apply { isDaemon = true } }
    private val cancelFlag = AtomicBoolean(false)
    private var nextId = 1L
    private var state = ChatState()

    val current: ChatState get() = synchronized(lock) { state }

    fun loadModel(file: File) {
        val engine = engineProvider()
        synchronized(lock) {
            if (state.isGenerating || state.isLoadingModel) return
            state = state.copy(isLoadingModel = true, notice = null)
        }
        publish()
        executor.execute {
            val result = runCatching { engine.load(file).getOrThrow() }
            synchronized(lock) {
                state = result.fold(
                    onSuccess = { state.copy(isLoadingModel = false, loadedModelName = file.name, notice = null) },
                    onFailure = { state.copy(isLoadingModel = false, loadedModelName = null, notice = it.message ?: "模型加载失败") }
                )
            }
            publish()
        }
    }

    /** 远程后端（OpenAI 兼容接口）不需要加载文件，直接标记为可用。 */
    fun markReady(name: String) {
        synchronized(lock) {
            if (state.isGenerating || state.isLoadingModel) return
            state = state.copy(loadedModelName = name, notice = null)
        }
        publish()
    }

    fun unloadModel() {
        synchronized(lock) {
            if (state.isGenerating || state.isLoadingModel) return
            state = state.copy(loadedModelName = null)
        }
        publish()
        executor.execute { runCatching { engineProvider().unload() } }
    }

    fun setNotice(msg: String) {
        synchronized(lock) { state = state.copy(notice = msg) }
        publish()
    }

    /** 发送一条用户消息并开始生成。正在生成或加载时返回 false。 */
    fun send(text: String, context: String? = null, displayText: String? = null, imageUri: String? = null, preCalls: List<ToolCall> = emptyList(), attachImage: Boolean = false): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val engine = engineProvider()

        val history: List<ChatMessage>
        val assistantId: Long
        synchronized(lock) {
            if (state.isGenerating || state.isLoadingModel) return false
            val userMsg = ChatMessage(nextId++, ChatRole.USER, trimmed, displayText = displayText, imageUri = imageUri, attachImage = attachImage)
            if (!engine.isAvailable || state.loadedModelName == null) {
                val why = if (!engine.isAvailable) "还没有配置对话后端。请到【模型】页填写 API 地址（如局域网的 llama-server / Ollama）。"
                else "请先到【模型】页配置对话后端。"
                state = state.copy(
                    messages = state.messages + userMsg + ChatMessage(nextId++, ChatRole.ASSISTANT, why, isError = true)
                )
                // 释放锁后再发布
                history = emptyList()
                assistantId = -1L
            } else {
                assistantId = nextId++
                history = buildHistory(state.messages + userMsg).let { h ->
                    // 联网搜索的参考资料只发给模型，不显示在界面里
                    if (context.isNullOrBlank()) h
                    else h.dropLast(1) + h.last().copy(content = context + "\n\n" + trimmed)
                }
                state = state.copy(
                    messages = state.messages + userMsg + ChatMessage(assistantId, ChatRole.ASSISTANT, ""),
                    isGenerating = true,
                    notice = null
                )
            }
        }
        publish()
        if (assistantId < 0) return true

        cancelFlag.set(false)
        if (agentTools.isNotEmpty() && agentEnabled()) {
            executor.execute { runAgentTurn(engine, history, assistantId) }
            return true
        }
        executor.execute {
            var curHistory = history
            var curId = assistantId
            var rounds = 0
            // 先执行界面要求的预调用（比如用户发图后先用反推模型识别、用户明确说“搜一下”）：
            // 每一次都是一张工具卡片 + 一对“AI 的调用 / 工具返回”消息，而不是拼进用户消息
            for (call in preCalls) {
                if (cancelFlag.get()) break
                val (_, ex) = runToolCall(call)
                curHistory = curHistory + ex
            }
            while (true) {
                val sb = StringBuilder()
                var lastPublish = 0L
                val t0 = System.currentTimeMillis()
                var tFirst = 0L
                val result = runCatching {
                    engine.generate(
                        curHistory, params,
                        onToken = { token ->
                            sb.append(token)
                            val now = System.currentTimeMillis()
                            if (tFirst == 0L) tFirst = now
                            if (now - lastPublish >= publishIntervalMs) {
                                lastPublish = now
                                updateAssistant(curId, sb.toString(), isError = false, generating = true)
                            }
                        },
                        isCancelled = { cancelFlag.get() }
                    ).getOrThrow()
                }
                val failure = result.exceptionOrNull()
                val text = sb.toString()
                // 模型自己决定调用工具：输出 [[tool: 名字 {参数}]]，应用执行后把结果作为“工具返回”交还给它，最多 3 轮
                val call = if (failure == null && rounds < MAX_TOOL_ROUNDS && !cancelFlag.get()) parseToolCall(text) else null
                if (call == null || chatTools().none { it.name == call.name }) {
                    if (failure != null && sb.isEmpty()) {
                        updateAssistant(curId, failure.message ?: "生成失败", isError = true, generating = false)
                    } else {
                        updateAssistant(curId, text, isError = false, generating = false)
                        val end = System.currentTimeMillis()
                        if (text.isNotBlank() && tFirst > 0L) setStats(curId, formatStats(tFirst - t0, end - tFirst, text.length) + (engine.runSummary()?.let { "|$it" } ?: ""))
                    }
                    break
                }
                removeMessage(curId)
                val (_, ex) = runToolCall(call)
                curHistory = curHistory + ex
                curId = addMessage(ChatKind.TEXT, "")
                rounds++
            }
        }
        return true
    }

    /** 执行一次工具调用：加一张“正在调用…”卡片，完成后更新成结果。返回 (卡片id, 要追加给模型的消息对)。 */
    private fun runToolCall(call: ToolCall): Pair<Long, List<ChatMessage>> {
        val tool = chatTools().firstOrNull { it.name == call.name }
        val cardId = addToolCard(call)
        val args: Map<String, Any?> = runCatching { MiniJson.parse(call.argsJson.ifBlank { "{}" }).asObject() }.getOrNull() ?: emptyMap()
        val res = runCatching {
            (tool ?: error("没有这个工具：${call.name}")).run(args)
        }
        val text = res.getOrElse { "工具调用失败：" + (it.message ?: it.javaClass.simpleName) }
        val hits = (tool as? HitsProvider)?.lastHits.orEmpty()
        updateToolCard(cardId, text, if (res.isSuccess) ToolState.DONE else ToolState.ERROR, hits)
        return cardId to toolExchange(call, text)
    }

    private fun addToolCard(call: ToolCall): Long {
        val id: Long
        synchronized(lock) {
            id = nextId++
            state = state.copy(messages = state.messages + ChatMessage(
                id, ChatRole.ASSISTANT, "", kind = ChatKind.TOOL, title = call.name,
                toolArgs = call.argsJson, toolState = ToolState.RUNNING
            ))
        }
        publish()
        return id
    }

    private fun updateToolCard(id: Long, content: String, st: ToolState, hits: List<SearchHit>) {
        synchronized(lock) {
            state = state.copy(messages = state.messages.map {
                if (it.id == id) it.copy(content = content, toolState = st, hits = hits, isError = st == ToolState.ERROR) else it
            })
        }
        publish()
    }

    private fun setStats(id: Long, stats: String) {
        synchronized(lock) { state = state.copy(messages = state.messages.map { if (it.id == id) it.copy(stats = stats) else it }) }
        publish()
    }

    /** 删掉某条消息以及它之后的所有消息（重新生成 / 编辑后重发用）；生成中不允许。 */
    fun removeFrom(id: Long): Boolean {
        synchronized(lock) {
            if (state.isGenerating) return false
            val i = state.messages.indexOfFirst { it.id == id }
            if (i < 0) return false
            state = state.copy(messages = state.messages.take(i), notice = null)
        }
        publish()
        return true
    }

    /** 停止当前生成，已经生成的内容会保留。 */
    fun stop() = cancelFlag.set(true)

    /** 载入一段已保存的对话（替换当前消息）；生成中不允许。 */
    fun loadMessages(list: List<ChatMessage>): Boolean {
        synchronized(lock) {
            if (state.isGenerating) return false
            state = state.copy(messages = list, notice = null)
            nextId = (list.maxOfOrNull { it.id } ?: 0L) + 1
        }
        publish()
        return true
    }

    fun clear() {
        synchronized(lock) {
            if (state.isGenerating) return
            state = state.copy(messages = emptyList(), notice = null)
        }
        publish()
    }

    fun shutdown() {
        cancelFlag.set(true)
        executor.shutdownNow()
    }

    private fun runAgentTurn(engine: LlmEngine, history: List<ChatMessage>, placeholderId: Long) {
        removeMessage(placeholderId)
        var liveId = -1L
        val sink = object : AgentSink {
            override fun onModelText(text: String) {
                if (liveId < 0) liveId = addMessage(ChatKind.THOUGHT, "")
                setMessage(liveId, text)
            }
            override fun onStep(kind: ChatKind, title: String, content: String, isError: Boolean) {
                if (liveId >= 0) { removeMessage(liveId); liveId = -1L }
                addMessage(kind, content, title, isError)
            }
        }
        try {
            AgentRunner(engine, agentTools, params, maxAgentSteps)
                .run(history.filter { it.role != ChatRole.SYSTEM }, sink) { cancelFlag.get() }
        } catch (e: Throwable) {
            if (liveId >= 0) removeMessage(liveId)
            addMessage(ChatKind.FINAL, e.message ?: "生成失败", "", true)
        }
        synchronized(lock) { state = state.copy(isGenerating = false) }
        publish()
    }

    private fun addMessage(kind: ChatKind, content: String, title: String = "", isError: Boolean = false): Long {
        val id: Long
        synchronized(lock) {
            id = nextId++
            val role = if (kind == ChatKind.OBSERVATION) ChatRole.SYSTEM else ChatRole.ASSISTANT
            state = state.copy(messages = state.messages + ChatMessage(id, role, content, isError, kind, title))
        }
        publish()
        return id
    }

    private fun setMessage(id: Long, content: String) {
        synchronized(lock) {
            state = state.copy(messages = state.messages.map { if (it.id == id) it.copy(content = content) else it })
        }
        publish()
    }

    private fun removeMessage(id: Long) {
        synchronized(lock) { state = state.copy(messages = state.messages.filterNot { it.id == id }) }
        publish()
    }

    private fun updateAssistant(id: Long, content: String, isError: Boolean, generating: Boolean) {
        synchronized(lock) {
            state = state.copy(
                messages = state.messages.map { if (it.id == id) it.copy(content = content, isError = isError) else it },
                isGenerating = generating
            )
        }
        publish()
    }

    /** 系统提示 + 最近 maxHistory 条（不含出错的消息）。 */
    private fun buildHistory(all: List<ChatMessage>): List<ChatMessage> {
        val expanded = all.flatMap { m ->
            when {
                m.kind == ChatKind.TOOL -> if (m.toolState == ToolState.RUNNING) emptyList() else toolExchange(ToolCall(m.title, m.toolArgs), m.content)
                !m.isError && (m.kind == ChatKind.TEXT || m.kind == ChatKind.FINAL) && m.content.isNotBlank() -> listOf(m)
                else -> emptyList()
            }
        }.takeLast(maxHistory())
        // 只有最后一张“发给模型看”的图会重新发送，旧图不再重复上传
        val lastImgId = all.lastOrNull { it.attachImage }?.id
        return listOf(ChatMessage(0L, ChatRole.SYSTEM, systemPrompt())) + expanded.map { if (it.attachImage && it.id != lastImgId) it.copy(attachImage = false) else it }
    }

    private fun publish() {
        val snapshot = synchronized(lock) { state }
        onChange(snapshot)
    }

    companion object {
        /** 首字耗时 + 生成速度。字数是粗略估计，不同模型的 token 数不同。 */
        fun formatStats(firstMs: Long, genMs: Long, chars: Int): String {
            val first = String.format(java.util.Locale.US, "%.1fs", firstMs / 1000.0)
            val speed = if (genMs > 300) String.format(java.util.Locale.US, "%.1f", chars * 1000.0 / genMs) else "-"
            return "$first|$speed"
        }

        private const val MAX_TOOL_ROUNDS = 3
        private val TOOL_MARK = Regex("\\[\\[tool:\\s*([a-z_]+)\\s*(\\{.*?\\})?\\s*\\]\\]", RegexOption.DOT_MATCHES_ALL)
        private val SEARCH_MARK = Regex("\\[\\[search:\\s*(.+?)\\s*\\]\\]")

        /** 从模型输出里找工具调用；兼容旧的 [[search: 关键词]] 写法。 */
        fun parseToolCall(text: String): ToolCall? {
            TOOL_MARK.find(text)?.let { return ToolCall(it.groupValues[1], it.groupValues[2].ifBlank { "{}" }) }
            SEARCH_MARK.find(text)?.let { m ->
                val q = m.groupValues[1].replace("\\", "\\\\").replace("\"", "\\\"")
                return ToolCall("web_search", "{\"query\":\"$q\"}")
            }
            return null
        }

        /** 写进模型上下文的一对消息：AI 自己发起的调用，和对应的“工具返回”（不是用户说的话）。 */
        fun toolExchange(call: ToolCall, result: String): List<ChatMessage> = listOf(
            ChatMessage(0L, ChatRole.ASSISTANT, "[[tool: ${call.name} ${call.argsJson}]]"),
            ChatMessage(0L, ChatRole.USER, "<tool_response name=\"${call.name}\">\n$result\n</tool_response>")
        )
        const val DEFAULT_SYSTEM_PROMPT = "你是一个友好、自然的中文助手，像朋友一样聊天，回答简短清楚。不确定时直接说明。"
    }
}
