package Shirakawa.LocalCueWord.llm

import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ChatRole { SYSTEM, USER, ASSISTANT }

/** 消息的展示类型：智能体模式下，思考/动作/工具结果会显示成卡片。 */
enum class ChatKind { TEXT, THOUGHT, ACTION, OBSERVATION, FINAL }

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
    val imageUri: String? = null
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
    private val maxHistory: Int = 24,
    private val params: GenerationParams = GenerationParams(),
    private val publishIntervalMs: Long = 50L,
    /** 非空时进入智能体模式：模型按 ReAct 格式调用这些只读工具。 */
    private val agentTools: List<AgentTool> = emptyList(),
    private val maxAgentSteps: Int = 5,
    /** 返回 false 时即使有工具也走普通对话（真实小模型不适合 ReAct）。 */
    private val agentEnabled: () -> Boolean = { true },
    /** 模型输出 [[search: 关键词]] 时调用，返回搜索结果文字（失败抛异常）。null = 不提供搜索工具。 */
    private val searchTool: ((String) -> String)? = null,
    /** 当前是否允许 AI 自己发起搜索。 */
    private val searchAllowed: () -> Boolean = { false },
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
    fun send(text: String, context: String? = null, displayText: String? = null, imageUri: String? = null): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val engine = engineProvider()

        val history: List<ChatMessage>
        val assistantId: Long
        synchronized(lock) {
            if (state.isGenerating || state.isLoadingModel) return false
            val userMsg = ChatMessage(nextId++, ChatRole.USER, trimmed, displayText = displayText, imageUri = imageUri)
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
            while (true) {
                val sb = StringBuilder()
                var lastPublish = 0L
                val result = runCatching {
                    engine.generate(
                        curHistory, params,
                        onToken = { token ->
                            sb.append(token)
                            val now = System.currentTimeMillis()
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
                // 模型自己判断需要联网时，输出 [[search: 关键词]]：先搜，再带着结果让它继续回答（最多一轮）
                val query = if (failure == null && rounds < 1 && searchTool != null && searchAllowed() && !cancelFlag.get())
                    SEARCH_MARK.find(text)?.groupValues?.get(1)?.trim() else null
                if (query.isNullOrBlank()) {
                    if (failure != null && sb.isEmpty()) {
                        updateAssistant(curId, failure.message ?: "生成失败", isError = true, generating = false)
                    } else {
                        updateAssistant(curId, text, isError = false, generating = false)
                    }
                    break
                }
                removeMessage(curId)
                addMessage(ChatKind.ACTION, query, title = "web_search")
                val found = runCatching { searchTool!!.invoke(query) }
                addMessage(ChatKind.OBSERVATION, found.getOrElse { "搜索失败：" + (it.message ?: "") }, title = "web_search", isError = found.isFailure)
                curId = addMessage(ChatKind.TEXT, "")
                curHistory = history +
                    ChatMessage(0L, ChatRole.ASSISTANT, "[[search: $query]]") +
                    ChatMessage(0L, ChatRole.USER, "[搜索结果]\n" + found.getOrElse { "（搜索失败，请凭已有知识回答，并说明没能联网）" } + "\n\n请根据以上结果回答我刚才的问题；与问题相关时标注来源编号。不要再输出 [[search: ...]]。")
                rounds++
            }
        }
        return true
    }

    /** 停止当前生成，已经生成的内容会保留。 */
    fun stop() = cancelFlag.set(true)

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
        val recent = all.filter { !it.isError && (it.kind == ChatKind.TEXT || it.kind == ChatKind.FINAL) && it.content.isNotBlank() }.takeLast(maxHistory)
        return listOf(ChatMessage(0L, ChatRole.SYSTEM, systemPrompt())) + recent
    }

    private fun publish() {
        val snapshot = synchronized(lock) { state }
        onChange(snapshot)
    }

    companion object {
        private val SEARCH_MARK = Regex("\\[\\[search:\\s*(.+?)\\s*\\]\\]")
        const val DEFAULT_SYSTEM_PROMPT = "你是一个友好、自然的中文助手，像朋友一样聊天，回答简短清楚。不确定时直接说明。"
    }
}
