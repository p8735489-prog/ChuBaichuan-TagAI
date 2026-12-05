@file:OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package Shirakawa.LocalCueWord

import Shirakawa.LocalCueWord.llm.*
import Shirakawa.LocalCueWord.llm.DownloadProgress
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.material.icons.filled.Psychology
import Shirakawa.LocalCueWord.ml.TaggerEngine
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.History
import androidx.compose.foundation.layout.navigationBarsPadding
import Shirakawa.LocalCueWord.llm.MiniJson.asObject
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ContentCopy
import kotlinx.coroutines.withContext
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.animation.core.animateFloat
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.togetherWith
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 新功能的界面文字：中文用户看中文，其他语言先显示英文。 */
private fun tr(zh: String, en: String): String = I18n.pick(zh, en)

val ChatTabIcon: ImageVector get() = Icons.Filled.Chat
fun chatTabLabel(): String = tr("对话", "Chat")

/** 告诉模型：当前接入了哪些工具（由应用在发送前自动执行，结果附在用户消息里）。 */
private fun capabilityNote(tools: List<AgentTool>): String {
    if (tools.isEmpty()) return ""
    return "\n\n[工具]\n你可以调用下面的工具来控制这个应用。需要时，只输出一行 [[tool: 名字 {JSON参数}]] 然后停止；应用执行后会用 <tool_response> 把结果交给你（那是你自己调用的结果，不是用户说的话），你再据此回答。平时正常聊天，只在用户要求或确实需要时才调用。用户让你搜索时，要先理解他真正想查什么，再把提炼出的核心关键词作为 query（去掉“请搜索”“帮我查”这类指令性的话，不要照抄整句），可以先回一句简短的话再调用。需要给用户看图片时用 image_search，拿到地址后用 Markdown 图片 ![描述](地址) 展示；引用搜索结果时在句子后面标注 [1] 这样的来源编号；识别图片时可以先 list_tagger_models 看有哪些模型，再用 tag_image 指定 model 和 threshold。\n" +
        tools.joinToString("\n") { "- ${it.name}：${it.description}" }
}

/** 把图片读成 data URL（最长边 1280，JPEG 85），给支持视觉的 API 模型用。 */
private fun imageToDataUrl(app: Context, uriStr: String): String? = runCatching {
    val uri = android.net.Uri.parse(uriStr)
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    app.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2560) sample *= 2
    val bmp = app.contentResolver.openInputStream(uri)?.use {
        android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: return@runCatching null
    val scale = 1280f / maxOf(bmp.width, bmp.height)
    val out = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
    val bos = java.io.ByteArrayOutputStream()
    out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, bos)
    "data:image/jpeg;base64," + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
}.getOrNull()

// ───────────────────────── 设置项 ─────────────────────────

/** 对话后端、下载源、推理设备的偏好。 */
object LlmPrefs {
    private fun sp(c: Context) = c.getSharedPreferences("llm_prefs", Context.MODE_PRIVATE)
    fun baseUrl(c: Context): String = sp(c).getString("base_url", "") ?: ""
    fun apiKey(c: Context): String = Shirakawa.LocalCueWord.auth.SecureStore.getSecret(sp(c), "api_key")
    fun model(c: Context): String = sp(c).getString("model", "") ?: ""

    /** auto / cpu / gpu / npu */
    fun device(c: Context): String = sp(c).getString("device", "auto") ?: "auto"
    fun source(c: Context): HfSource = HfSource.fromId(sp(c).getString("hf_source", HfSource.HF_MIRROR.id))

    /** 用户选的下载线程数，实际生效值不会超过本机档位。 */
    fun dlThreads(c: Context): Int {
        val max = DeviceTier.maxThreads(c)
        return sp(c).getInt("dl_threads", 8).coerceIn(1, max)
    }

    fun setDlThreads(c: Context, n: Int) = sp(c).edit().putInt("dl_threads", n).apply()

    /** local = 本地轻量助手，gguf = 本机 llama.cpp 跑 GGUF，api = OpenAI 兼容接口 */
    fun mode(c: Context): String = if (sp(c).getString("chat_mode", "gguf") == "api") "api" else "gguf"

    /** 对话里选中的本地 GGUF 文件的绝对路径（mode = gguf 时使用）。 */
    fun activeGguf(c: Context): String = sp(c).getString("active_gguf", "") ?: ""

    /** 推理线程：用大约 3/4 的核心，留一些给界面。 */
    /**
     * 推理线程数：优先数“大核 + 中核”（最高频率 ≥ 最大值 80% 的核心），生成阶段受内存带宽限制，线程再多也没有收益，所以上限 5；
     * 读不到频率信息时退回“核心数的一半，限制在 2~4”。
     */
    fun inferThreads(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        val freqs = (0 until cores).mapNotNull {
            runCatching { java.io.File("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }
        if (freqs.size == cores && freqs.isNotEmpty()) {
            val top = freqs.max()
            val fast = freqs.count { it >= top * 0.8 }
            if (fast >= 2) return fast.coerceIn(2, 5)
        }
        return (cores / 2).coerceIn(2, 4)
    }

    // ── 对话上下文（用户可调）──
    /** 本地模型的上下文窗口（token）。越大能记得越多，但更占内存；改动在下次加载模型时生效。 */
    fun contextSize(c: Context): Int = sp(c).getInt("ctx_size", 4096).coerceIn(1024, 32768)
    fun setContextSize(c: Context, v: Int) = sp(c).edit().putInt("ctx_size", v).apply()
    /** 每次发给模型的最近消息条数（API 和本地都生效）。 */
    // 本地推理高级参数
    fun gpuLayers(c: Context): Int = sp(c).getInt("gpu_layers", -1)
    fun mmap(c: Context): Boolean = sp(c).getBoolean("load_mmap", true)
    fun mlock(c: Context): Boolean = sp(c).getBoolean("load_mlock", false)
    fun repack(c: Context): Boolean = sp(c).getBoolean("repack", true)
    fun topK(c: Context): Int = sp(c).getInt("top_k", 40)
    fun repeatPenalty(c: Context): Float = sp(c).getFloat("repeat_penalty", 1.0f)
    fun kvQuant(c: Context): Int = sp(c).getInt("kv_quant", 0)
    fun minP(c: Context): Float = sp(c).getFloat("min_p", 0f)
    /** 闲置多少分钟后自动卸载本地模型（0 = 不卸载）。 */
    fun idleUnloadMin(c: Context): Int = sp(c).getInt("idle_unload_min", 10)
    fun showMonitor(c: Context): Boolean = sp(c).getBoolean("show_monitor", true)
    fun advanced(c: Context) = LlamaAdvanced(
        gpuLayers = gpuLayers(c),
        loadMode = (if (mmap(c)) 1 else 0) or (if (mlock(c)) 2 else 0),
        repack = if (repack(c)) 1 else 0,
        topK = topK(c), minP = minP(c), repeatPenalty = repeatPenalty(c), kvQuant = kvQuant(c)
    )

    fun historyLimit(c: Context): Int = sp(c).getInt("history_limit", 24).coerceIn(2, 200)
    fun setHistoryLimit(c: Context, v: Int) = sp(c).edit().putInt("history_limit", v).apply()

    // ── 联网搜索 ──
    fun searchEnabled(c: Context): Boolean = sp(c).getBoolean("web_search", false)
    fun setSearchEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("web_search", v).apply()
    fun searchProvider(c: Context): SearchProvider = SearchProvider.fromId(sp(c).getString("search_provider", "bing") ?: "bing")
    fun searchKey(c: Context, p: SearchProvider): String = Shirakawa.LocalCueWord.auth.SecureStore.getSecret(sp(c), "search_key_${p.id}")
    /** api = 应用自己调用搜索服务；official = 用 API 模型厂商自带的搜索 */
    fun searchSource(c: Context): String = if (sp(c).getString("search_source", "api") == "official") "official" else "api"

    /** 当前 API 模型是否支持官方搜索（本地 GGUF 一律不支持）。 */
    fun officialSupported(c: Context): Boolean = mode(c) == "api" && OfficialSearch.supports(baseUrl(c), model(c))

    /** off / api / official：综合开关、来源和模型支持情况，官方搜索不被支持时退回 API 搜索。 */
    fun searchMode(c: Context): String = when {
        !searchEnabled(c) -> "off"
        searchSource(c) == "official" && officialSupported(c) -> "official"
        else -> "api"
    }

    fun searchCount(c: Context): Int = sp(c).getInt("search_count", 5).coerceIn(1, 10)

    fun putString(c: Context, key: String, value: String) =
        if (key == "api_key" || key.startsWith("search_key_")) Shirakawa.LocalCueWord.auth.SecureStore.putSecret(sp(c), key, value)
        else sp(c).edit().putString(key, value).apply()

    fun backendName(c: Context): String {
        val m = model(c).trim()
        if (m.isNotEmpty()) return m
        return HfApi.hostOf(baseUrl(c)).ifEmpty { baseUrl(c) }
    }
}

/**
 * 按芯片强度开放下载线程档位：
 * 核心数多、内存大的机器才开放 16x / 24x，避免弱机同时开太多连接拖慢整机。
 */
object DeviceTier {
    const val OPTIONS_TOP = 24

    fun cores(): Int = Runtime.getRuntime().availableProcessors()

    fun ramGb(c: Context): Double {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return 0.0
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem / (1024.0 * 1024.0 * 1024.0)
    }

    fun maxThreads(c: Context): Int = maxThreadsFor(cores(), ramGb(c))

    /** 纯函数，方便测试：8 核 + 11.5GB 以上 → 24；8 核 + 7.5GB 以上 → 16；6 核以上 → 8；其余 4。 */
    fun maxThreadsFor(cores: Int, ramGb: Double): Int = when {
        cores >= 8 && ramGb >= 11.5 -> 24
        cores >= 8 && ramGb >= 7.5 -> 16
        cores >= 6 -> 8
        else -> 4
    }
}

// ───────────────────────── 全局会话（切换标签页不丢） ─────────────────────────

object ChatSession {
    var state by mutableStateOf(ChatState())

    /** 模型页当前显示哪一块：0 = 反推模型，1 = GGUF 对话模型。 */
    var modelSection by mutableStateOf(0)

    /** 对话模式："gguf" 本机模型 / "api" OpenAI 兼容接口。 */
    var mode by mutableStateOf("gguf")

    /** 对话里选中的待反推图片。 */
    var pendingImage by mutableStateOf<android.net.Uri?>(null)

    /** 当前对话的存档 id；清空/新对话时换新。 */
    var currentId by mutableStateOf(ChatStore.newId())
    private var lastSaved = 0

    private fun autosave(app: Context, st: ChatState) {
        if (st.isGenerating || st.messages.isEmpty()) return
        val sig = st.messages.size * 31 + (st.messages.lastOrNull()?.content?.length ?: 0)
        if (sig == lastSaved) return
        lastSaved = sig
        val id = currentId
        Thread { ChatStore.save(app, id, st.messages) }.start()
    }

    fun newChat(c: ChatController) { if (!state.isGenerating) { c.clear(); currentId = ChatStore.newId(); lastSaved = 0; lastImage = null } }

    /** 取出某条用户消息，删掉它和之后的内容；返回它，供“编辑后重发”放回输入框或“重新生成”直接再发。 */
    fun rewind(c: ChatController, userMsgId: Long): ChatMessage? {
        if (state.isGenerating) return null
        val m = state.messages.firstOrNull { it.id == userMsgId && it.role == ChatRole.USER } ?: return null
        return if (c.removeFrom(userMsgId)) m else null
    }

    /** 重新生成：回到最后一条用户消息再发一次（content 里已含当时的识别结果等，不会再重复调用）。 */
    fun regenerate(c: ChatController) {
        val last = state.messages.lastOrNull { it.role == ChatRole.USER } ?: return
        val m = rewind(c, last.id) ?: return
        c.send(m.content, null, m.displayText, m.imageUri, emptyList(), m.attachImage)
    }

    fun openChat(app: Context, c: ChatController, id: String) {
        if (state.isGenerating) return
        val msgs = ChatStore.load(app, id)
        if (c.loadMessages(msgs)) { currentId = id; lastSaved = 0; lastImage = null }
    }

    private var controller: ChatController? = null
    private var hubController: GgufHub? = null

    @Synchronized
    fun hub(context: Context): GgufHub =
        hubController ?: GgufHub(context.applicationContext).also { hubController = it }

    @Synchronized
    fun chat(context: Context): ChatController {
        controller?.let { return it }
        val app = context.applicationContext
        val apiEngine = OpenAiCompatEngine({ LlmPrefs.baseUrl(app) }, { LlmPrefs.apiKey(app) }, { LlmPrefs.model(app) }, { LlmPrefs.searchMode(app) == "official" }, { imageToDataUrl(app, it) })
        val llama = llamaEngine(app)
        mode = LlmPrefs.mode(app)
        tagTool = TagImageTool(app) { lastImage ?: pendingImage }
        val webTool = WebSearchTool({ LlmPrefs.searchProvider(app) }, { LlmPrefs.searchKey(app, it) }, { LlmPrefs.searchCount(app) })
        val imageTool = ImageSearchTool { LlmPrefs.searchCount(app) }
        val extra = listOf(ListTaggerModelsTool(app), tagTool!!, HistoryTool(app), imageTool)
        val toolsNow = { buildList<AgentTool> { if (LlmPrefs.searchMode(app) == "api") add(webTool); addAll(extra) } }
        val c = ChatController(
            engineProvider = { if (mode == "api") apiEngine else llama },
            maxHistory = { LlmPrefs.historyLimit(app) },
            agentEnabled = { false },
            // 把应用的能力告诉模型：知道自己有哪些工具、怎么调用、结果会以 <tool_response> 返回
            systemPrompt = { PromptStore.activeText(app) + capabilityNote(toolsNow()) },
            chatTools = toolsNow,
            onChange = { state = it; autosave(app, it) }
        )
        controller = c
        applyReady(c, app)
        return c
    }

    /** 最近一次发送的图片：AI 之后调用 tag_image 时用它。 */
    @Volatile var lastImage: android.net.Uri? = null

    private var llama: LlamaCppEngine? = null
    private var tagTool: TagImageTool? = null

    /**
     * 发送。imageMode：tagger = 先用反推模型识别（显示成“正在调用 xx 识别”卡片）；vision = 把图片直接发给自带视觉的模型。
     * 用户明确说“搜一下”时，先执行一次搜索卡片；其余情况由 AI 自己决定要不要调用工具。
     */
    fun sendWithImage(context: Context, text: String, imageMode: String = "tagger") {
        val app = context.applicationContext
        val c = chat(app)
        val uri = pendingImage
        if (uri != null) { lastImage = uri; pendingImage = null }
        val calls = mutableListOf<ToolCall>()
        if (uri != null && imageMode == "tagger") calls += ToolCall("tag_image", "{}")
        val body = text.ifBlank {
            if (uri == null) text else if (imageMode == "vision") tr("请看这张图", "Please look at this image") else tr("请整理这些标签", "Please tidy these tags")
        }
        c.send(body, null, displayText = text, imageUri = uri?.toString(), preCalls = calls, attachImage = uri != null && imageMode == "vision")
    }

    /** API 模型名是否看起来自带视觉能力（识别不到就当没有，不打扰用户）。 */
    fun apiHasVision(app: Context): Boolean {
        if (LlmPrefs.mode(app) != "api") return false
        val m = LlmPrefs.model(app).lowercase()
        return listOf("vl", "vision", "4o", "gpt-4.1", "gpt-5", "claude", "gemini", "llava", "pixtral", "minicpm-v", "internvl", "glm-4v", "omni", "qvq", "grok-4", "grok-2-vision", "llama-4", "gemma-3", "gemma3")
            .any { m.contains(it) }
    }

    @Synchronized
    fun llamaEngine(app: Context): LlamaCppEngine =
        llama ?: (LlamaCppEngine(
            threads = { LlmPrefs.inferThreads() }, device = { LlmPrefs.device(app) }, contextSize = { LlmPrefs.contextSize(app) },
            adv = { LlmPrefs.advanced(app) },
            memBudgetMb = {
                // 留给“模型 + KV 缓存”的内存：当前可用内存的 80%，且不超过总内存的 55%，给系统和本应用其它部分留余地
                val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
                minOf(mi.availMem / 1048576.0 * 0.8, mi.totalMem / 1048576.0 * 0.55).toInt()
            },
            totalRamGb = { DeviceTier.ramGb(app) }
        ).also {
            LlamaNative.libDir = app.applicationInfo.nativeLibraryDir; llama = it
            // 每分钟检查一次：闲置够久就卸载模型，下次发送自动重新加载
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "llama-idle").apply { isDaemon = true } }
                .scheduleWithFixedDelay({ runCatching { it.unloadIfIdle(LlmPrefs.idleUnloadMin(app)) } }, 1, 1, java.util.concurrent.TimeUnit.MINUTES)
        })

    /** 系统内存紧张（应用在后台 / 前台但内存告急）时，没在生成就释放本地模型。 */
    fun onTrimMemory(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            runCatching { llama?.releaseKeepingFile() }
        }
    }

    private fun applyReady(c: ChatController, app: Context) {
        if (mode == "gguf") {
            val f = File(LlmPrefs.activeGguf(app))
            if (f.isFile) c.loadModel(f) else c.unloadModel()
        } else if (LlmPrefs.baseUrl(app).isNotBlank()) c.markReady(LlmPrefs.backendName(app))
        else c.unloadModel()
    }

    /** 切换模式或改了后端配置之后，刷新“是否可用”的状态。 */
    fun refreshReady(context: Context) {
        val app = context.applicationContext
        applyReady(chat(app), app)
    }

    /** 选中一个本地 GGUF 模型并立即加载。 */
    fun selectGguf(context: Context, file: File) {
        val app = context.applicationContext
        val c = chat(app)
        if (c.current.isGenerating || c.current.isLoadingModel) return
        LlmPrefs.putString(app, "active_gguf", file.absolutePath)
        LlmPrefs.putString(app, "chat_mode", "gguf")
        mode = "gguf"
        c.loadModel(file)
    }

    /** 选中 API 后端里的某个模型。 */
    fun selectApiModel(context: Context, model: String) {
        val app = context.applicationContext
        LlmPrefs.putString(app, "model", model)
        setMode(app, "api")
    }

    fun setMode(context: Context, newMode: String) {
        val app = context.applicationContext
        // 离开本机引擎时释放模型内存（在后台线程，避免卡界面）
        if (mode == "gguf" && newMode != "gguf") Thread { runCatching { llama?.unload() } }.start()
        mode = newMode
        LlmPrefs.putString(app, "chat_mode", newMode)
        refreshReady(app)
    }
}

// ───────────────────────── 模型库控制器 ─────────────────────────

class GgufHub(private val app: Context) {
    val library = GgufLibrary(File(app.getExternalFilesDir(null) ?: app.filesDir, "gguf_models"))
    val client = HfClient()
    private val downloader = GgufDownloader(threads = { LlmPrefs.dlThreads(app) })
    private val io = Executors.newFixedThreadPool(2) { r -> Thread(r, "gguf-hub").apply { isDaemon = true } }
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    private var searchGen = 0

    var source by mutableStateOf(LlmPrefs.source(app))
    var tagInput by mutableStateOf("")
    var keyword by mutableStateOf("")
    var sort by mutableStateOf(HfSort.DOWNLOADS)

    var results by mutableStateOf<List<HfModelSummary>>(emptyList())
    var searched by mutableStateOf(false)
    var searching by mutableStateOf(false)
    var searchError by mutableStateOf<String?>(null)
    private var nextUrl: String? = null
    private var nextSource: HfSource = source
    val hasMore: Boolean get() = nextUrl != null

    var selectedRepo by mutableStateOf<HfModelSummary?>(null)
    var variants by mutableStateOf<List<HfGgufVariant>?>(null)
    var variantsLoading by mutableStateOf(false)
    var variantsError by mutableStateOf<String?>(null)

    var downloading by mutableStateOf(false)
    var downloadLabel by mutableStateOf("")
    var progress by mutableStateOf<DownloadProgress?>(null)
    var downloadMessage by mutableStateOf<String?>(null)
    var pausing by mutableStateOf(false)
    var canResume by mutableStateOf(false)
    private var lastRepo: String? = null
    private var lastVariant: HfGgufVariant? = null

    var local by mutableStateOf<List<LocalGguf>>(emptyList())
    var importing by mutableStateOf(false)
    var importMessage by mutableStateOf<String?>(null)

    init {
        refreshLocal()
    }

    fun changeSource(s: HfSource) {
        source = s
        LlmPrefs.putString(app, "hf_source", s.id)
    }

    fun toggleTag(tag: String) {
        val tags = HfApi.parseTagInput(tagInput)
        tagInput = (if (tag in tags) tags - tag else tags + tag).joinToString(" ")
    }

    fun search() {
        val gen = ++searchGen
        searching = true
        searchError = null
        selectedRepo = null
        val src = source
        val tags = HfApi.parseTagInput(tagInput)
        val q = keyword.trim()
        val s = sort
        io.execute {
            try {
                val page = client.search(src, q, tags, s, 20)
                if (gen == searchGen) {
                    results = page.models
                    nextUrl = page.nextUrl
                    nextSource = page.usedSource
                    searched = true
                }
            } catch (e: Exception) {
                if (gen == searchGen) searchError = e.message ?: tr("搜索失败", "Search failed")
            } finally {
                if (gen == searchGen) searching = false
            }
        }
    }

    fun loadMore() {
        val url = nextUrl ?: return
        if (searching) return
        val gen = searchGen
        val src = nextSource
        searching = true
        io.execute {
            try {
                val page = client.searchNext(url, src)
                if (gen == searchGen) {
                    results = (results + page.models).distinctBy { it.id }
                    nextUrl = page.nextUrl
                }
            } catch (e: Exception) {
                if (gen == searchGen) searchError = e.message ?: tr("加载失败", "Load failed")
            } finally {
                if (gen == searchGen) searching = false
            }
        }
    }

    fun openRepo(m: HfModelSummary) {
        selectedRepo = m
        variants = null
        variantsError = null
        variantsLoading = true
        val src = source
        io.execute {
            try {
                val res = client.listGgufVariants(src, m.id)
                if (selectedRepo?.id == m.id) variants = res.variants
            } catch (e: Exception) {
                if (selectedRepo?.id == m.id) variantsError = e.message ?: tr("读取文件列表失败", "Failed to list files")
            } finally {
                if (selectedRepo?.id == m.id) variantsLoading = false
            }
        }
    }

    fun closeRepo() {
        selectedRepo = null
    }

    fun download(repoId: String, v: HfGgufVariant) {
        if (downloading) return
        downloading = true
        pausing = false
        canResume = false
        lastRepo = repoId
        lastVariant = v
        downloadLabel = "$repoId · ${v.label}"
        progress = null
        downloadMessage = null
        cancelFlag.set(false)
        val src = source
        io.execute {
            val result = try {
                downloader.download(repoId, v, src, library.repoDir(repoId), { progress = it }, { cancelFlag.get() })
            } catch (e: Exception) {
                DownloadResult.Failure(e.message ?: tr("下载失败", "Download failed"))
            }
            downloadMessage = when (result) {
                is DownloadResult.Success -> tr("✅ 已下载：", "✅ Downloaded: ") + result.files.joinToString { it.name }
                is DownloadResult.Failure -> "❌ " + result.message
                DownloadResult.Cancelled -> tr("⏸ 已暂停，已下载的部分会保留，再点下载会继续", "⏸ Paused. Partial data is kept; tap download to resume")
            }
            canResume = result === DownloadResult.Cancelled || result is DownloadResult.Failure
            downloading = false
            pausing = false
            progress = null
            local = library.list()
        }
    }

    /** 暂停：立刻给界面反馈，下载线程最多 200ms 内停下（已下载的部分保留）。 */
    fun cancelDownload() {
        if (!downloading || pausing) return
        pausing = true
        cancelFlag.set(true)
    }

    /** 从上次暂停或失败的地方继续。 */
    fun resume() {
        val repo = lastRepo ?: return
        val v = lastVariant ?: return
        download(repo, v)
    }

    fun refreshLocal() {
        io.execute { local = library.list() }
    }

    fun delete(m: LocalGguf) {
        io.execute {
            library.delete(m)
            local = library.list()
        }
    }

    fun importUri(context: Context, uri: Uri) {
        if (importing) return
        importing = true
        importMessage = null
        val resolver = context.applicationContext.contentResolver
        io.execute {
            try {
                var name = "model.gguf"
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { name = it }
                }
                val stream = resolver.openInputStream(uri) ?: throw java.io.IOException(tr("无法读取这个文件", "Cannot read this file"))
                val r = stream.use { library.importStream(name, it, { b -> importMessage = tr("正在导入… ", "Importing… ") + GgufDownloader.formatBytes(b) }) }
                importMessage = r.fold(
                    onSuccess = { tr("✅ 已导入：", "✅ Imported: ") + it.name },
                    onFailure = { "❌ " + (it.message ?: tr("导入失败", "Import failed")) }
                )
            } catch (e: Exception) {
                importMessage = "❌ " + (e.message ?: tr("导入失败", "Import failed"))
            } finally {
                importing = false
                local = library.list()
            }
        }
    }
}

// ───────────────────────── 通用小组件 ─────────────────────────

@Composable
fun SettingsActionButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.clip(RoundedCornerShape(22.dp))) {
        Icon(Icons.Filled.Settings, contentDescription = tr("设置", "Settings"))
    }
}

@Composable
private fun SectionCard(title: String, icon: ImageVector? = null, content: @Composable () -> Unit) {
    // 与 3.6 的设置卡片一致：26dp 圆角、surface 底色并跟随自定义背景的卡片透明度
    Card(
        modifier = Modifier.fillMaxWidth().animateContentSize(androidx.compose.animation.core.tween(300, easing = androidx.compose.animation.core.FastOutSlowInEasing)),
        shape = RoundedCornerShape(26.dp),
        colors = themedCardColors()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (icon != null) Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            content()
        }
    }
}

/** Material 3 单选分段按钮。 */
@Composable
private fun <T> Segmented(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    isEnabled: (T) -> Boolean = { true }
) {
    val cur = options.indexOfFirst { it.first == selected }.toString()
    // 选项多或文字长时自动换行排布（按内容宽度），保证每个标签都完整显示
    val wrap = options.size > 3 || options.any { it.second.length > 7 }
    if (wrap) {
        FlowRow(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEachIndexed { index, option ->
                SettingsSegmentButton(
                    value = index.toString(), current = cur, label = option.second,
                    onSelect = { onSelect(option.first) }, enabled = isEnabled(option.first)
                )
            }
        }
    } else Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { index, option ->
            SettingsSegmentButton(
                value = index.toString(),
                current = cur,
                label = option.second,
                onSelect = { onSelect(option.first) },
                modifier = Modifier.weight(1f),
                enabled = isEnabled(option.first)
            )
        }
    }
}

// ───────────────────────── 对话页 ─────────────────────────

@Composable
fun ChatTabScreen(modifier: Modifier = Modifier, bottomBarHeight: androidx.compose.ui.unit.Dp = 0.dp, onOpenModels: () -> Unit, onOpenSettings: () -> Unit = {}) {
    val context = LocalContext.current
    val controller = remember { ChatSession.chat(context) }
    val state = ChatSession.state
    val mode = ChatSession.mode
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val lastLength = state.messages.lastOrNull()?.content?.length ?: 0
    val imageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) ChatSession.pendingImage = uri
    }

    LaunchedEffect(state.messages.size, lastLength) {
        if (state.messages.isNotEmpty()) {
            listState.scrollToItem(state.messages.size - 1)
            // 生成中最后一条会越来越高，滚到它的底部，才看得到最新打出的字
            if (lastLength > 0) listState.scrollBy(100000f)
        }
    }

    // 输入法留白用标准 imePadding（上层已 consumeWindowInsets 掉底栏高度，所以不会重复计算）；
    // 离开界面（去相册选图 / 切应用）时取消焦点，回来后输入框一定回到底部
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) focusManager.clearFocus() }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    Column(modifier = modifier.fillMaxSize().imePadding()) {
        // 顶部：模型胶囊（点开切换本地 GGUF / API）+ 清空
        var showSwitcher by remember { mutableStateOf(false) }
        var showHistory by remember { mutableStateOf(false) }
        if (showHistory) {
            ChatHistorySheet(
                onDismiss = { showHistory = false },
                onOpen = { id -> ChatSession.openChat(context, controller, id); showHistory = false },
                onNew = { ChatSession.newChat(controller); showHistory = false }
            )
        }
        if (showSwitcher) {
            ModelSwitcherSheet(
                onDismiss = { showSwitcher = false },
                onOpenModels = { showSwitcher = false; onOpenModels() }
            )
        }
        val subtitle = when (mode) {
            "gguf" -> tr("本机运行 · llama.cpp", "On-device · llama.cpp") + (ChatSession.llamaEngine(context).lastDeviceNote.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            "api" -> tr("OpenAI 兼容接口", "OpenAI-compatible API")
            else -> ""
        }
        // 新顶栏：左边是"对话 + 运行位置"两行标题，右边三个图标；模型选择与联网开关移到底部输入卡片里
        Row(
            modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(chatTabLabel(), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            FilledTonalIconButton(onClick = { showHistory = true }) { Icon(Icons.Filled.History, contentDescription = tr("历史", "History")) }
            FilledTonalIconButton(onClick = { ChatSession.newChat(controller) }, enabled = !state.isGenerating && state.messages.isNotEmpty()) {
                Icon(Icons.Filled.Add, contentDescription = tr("新对话", "New chat"))
            }
            IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, contentDescription = tr("设置", "Settings")) }
        }

        if (mode == "gguf" && state.loadedModelName != null && LlmPrefs.showMonitor(context)) ChatMonitorBar(generating = state.isGenerating)

        Box(modifier = Modifier.weight(1f).fillMaxWidth().fadeTopEdge(14.dp)) {
            if (state.messages.isEmpty()) {
                ChatEmptyState(mode = mode, onPick = { input = it })
            } else {
                // 每条回答对应“最近一次联网搜索”的来源，用于把 [1] 这样的角标变成可点的来源
                val sourcesById = remember(state.messages) {
                    val map = HashMap<Long, List<SearchHit>>(); var cur = emptyList<SearchHit>()
                    for (m in state.messages) {
                        if (m.role == ChatRole.USER) cur = emptyList()
                        else if (m.kind == ChatKind.TOOL && m.title == "web_search") cur = m.hits
                        else if (m.kind == ChatKind.TEXT && cur.isNotEmpty()) map[m.id] = cur
                    }
                    map
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(state.messages, key = { it.id }) { msg ->
                        Box((if (state.isGenerating && msg.id == state.messages.lastOrNull()?.id) Modifier else Modifier.animateItem()).enterRise()) { ChatBubble(msg, generating = state.isGenerating, sources = sourcesById[msg.id].orEmpty(), isLastReply = msg.id == state.messages.lastOrNull { it.role == ChatRole.ASSISTANT && it.kind != ChatKind.TOOL }?.id, onRegenerate = { ChatSession.regenerate(controller) }, onEdit = { m -> ChatSession.rewind(controller, m.id)?.let { input = it.displayText ?: it.content; it.imageUri?.let { u -> ChatSession.pendingImage = android.net.Uri.parse(u) } } }) }
                    }
                }
            }
        }

        state.notice?.let { msg ->
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.padding(12.dp))
            }
        }

        if (mode == "gguf" && state.loadedModelName == null && !state.isLoadingModel && state.notice == null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("还没有选择本地模型。点上方模型名，选一个已下载的 GGUF。", "No local model selected. Tap the model name above to pick a downloaded GGUF."), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = onOpenModels) { Text(tr("去下载", "Download")) }
                }
            }
        }

        if (mode == "api" && state.loadedModelName == null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr("还没有配置 API。填入地址（局域网的 llama-server / Ollama，或云端接口）后就能聊天。", "No API configured yet. Enter an OpenAI-compatible address to chat."),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onOpenModels) { Text(tr("去配置", "Set up")) }
                }
            }
        }

        ChatSession.pendingImage?.let { pending ->
            // 待发送的图片：缩略图 + 右上角关闭，一直显示在输入栏上方
            Box(Modifier.padding(bottom = 6.dp).size(72.dp)) {
                Box(Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp))) { ChatImage(pending.toString()) }
                IconButton(
                    onClick = { ChatSession.pendingImage = null },
                    modifier = Modifier.align(Alignment.TopEnd).size(24.dp)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), CircleShape)
                ) { Icon(Icons.Filled.Close, contentDescription = tr("移除图片", "Remove image"), modifier = Modifier.size(14.dp)) }
            }
        }

        // 输入栏：一条药丸 —— 相册键 + 输入 + 发送
        var askImageFor by remember { mutableStateOf<String?>(null) }
        askImageFor?.let { sendText ->
            // 像 Claude 小窗那样：每次发图都问一下用哪种方式识别
            val taggerName = TaggerEngine.scanModelConfigs(context).firstOrNull {
                it.id == (Shirakawa.LocalCueWord.lan.LanApiPrefs.prefs(context).getString("selected_ai_model_id", TaggerEngine.DEFAULT_MODEL_ID))
            }?.id ?: tr("反推模型", "tagger")
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { askImageFor = null },
                shape = RoundedCornerShape(28.dp),
                title = { Text(tr("这张图怎么识别？", "How should this image be read?")) },
                text = { Text(tr("当前模型自带视觉，可以直接看图；也可以用普通的反推模型输出 tag：", "The current model has vision and can look at it directly, or a tagger can output tags: ") + taggerName) },
                confirmButton = { TextButton(onClick = { askImageFor = null; ChatSession.sendWithImage(context, sendText, "vision"); input = "" }) { Text(tr("模型自带视觉", "Model vision")) } },
                dismissButton = { TextButton(onClick = { askImageFor = null; ChatSession.sendWithImage(context, sendText, "tagger"); input = "" }) { Text(tr("反推模型 · ", "Tagger · ") + taggerName) } }
            )
        }
        val canSend = (input.isNotBlank() || ChatSession.pendingImage != null) && !state.isLoadingModel && state.loadedModelName != null
        val pillLabel = when (mode) {
            "gguf" -> File(LlmPrefs.activeGguf(context)).name.removeSuffix(".gguf").ifBlank { tr("选择本地模型", "Pick a local model") }
            else -> state.loadedModelName ?: tr("配置 API", "Set up API")
        }
        var webOn by remember { mutableStateOf(LlmPrefs.searchEnabled(context)) }
        // 输入卡片：上面输入文字，下面一排工具（相册 · 模型名 · 联网）+ 右侧发送
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceColorAtElevation(8.dp)
        ) {
            Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
                androidx.compose.foundation.text.BasicTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 24.dp, max = 140.dp).padding(end = 8.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 5,
                    decorationBox = { inner ->
                        Box {
                            if (input.isEmpty()) Text(tr("给 ", "Message ") + pillLabel + tr(" 发消息", ""), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            inner()
                        }
                    }
                )
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(
                        onClick = { imageLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        enabled = !state.isGenerating, modifier = Modifier.size(40.dp)
                    ) { Icon(Icons.Filled.AddPhotoAlternate, contentDescription = tr("选择图片", "Pick image")) }
                    // 当前 AI 模型名：点开切换
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f),
                        modifier = Modifier.weight(1f, fill = false).clip(RoundedCornerShape(50)).clickable(enabled = !state.isGenerating) { showSwitcher = true }
                    ) {
                        Row(Modifier.padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (state.isLoadingModel) CircularProgressIndicator(Modifier.size(12.dp).padding(end = 0.dp), strokeWidth = 2.dp)
                            Text(pillLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).padding(start = if (state.isLoadingModel) 6.dp else 0.dp))
                            Icon(Icons.Filled.ExpandMore, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                    FilterChip(
                        selected = webOn,
                        onClick = { webOn = !webOn; LlmPrefs.setSearchEnabled(context, webOn) },
                        label = { Text(tr("联网", "Web")) },
                        leadingIcon = { Icon(Icons.Filled.Public, null, Modifier.size(16.dp)) }
                    )
                    Spacer(Modifier.weight(1f))
                    ChatSendButton(
                        isActionable = state.isGenerating || canSend,
                        isBusy = state.isLoadingModel,
                        showStop = state.isGenerating,
                        onClick = {
                            if (state.isGenerating) {
                                controller.stop()
                            } else {
                                val hasImage = ChatSession.pendingImage != null
                                if (hasImage && ChatSession.apiHasVision(context)) {
                                    askImageFor = input
                                } else if (hasImage || input.isNotBlank()) {
                                    ChatSession.sendWithImage(context, input)
                                    input = ""
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

/** 推理监控条：生成中每 0.5 秒刷新，平时 3 秒；点一下展开详情。数值来自 llama.cpp 计时与系统内存统计。 */
@Composable
private fun ChatMonitorBar(generating: Boolean) {
    val context = LocalContext.current
    val engine = remember { ChatSession.llamaEngine(context) }
    var m by remember { mutableStateOf(engine.metrics()) }
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(generating) {
        while (true) { m = withContext(kotlinx.coroutines.Dispatchers.Default) { engine.metrics() }; kotlinx.coroutines.delay(if (generating) 500 else 3000) }
    }
    fun f1(v: Double?) = v?.let { "%.1f".format(java.util.Locale.US, it) } ?: "—"
    fun tok(n: Int) = if (n >= 1000) "%.1fk".format(java.util.Locale.US, n / 1000.0) else n.toString()
    val cur = m
    val line = if (engine.idleUnloaded) tr("模型已因闲置或内存紧张卸载，下次发送会自动重新加载", "Model unloaded (idle / low memory); it reloads on the next message")
    else if (cur == null) tr("推理监控：发一条消息后显示速度", "Monitor: speed shows after the first message")
    else tr("提示 ", "Prompt ") + f1(cur.ppSpeed) + " · " + tr("生成 ", "Gen ") + f1(cur.tgSpeed) + " t/s · KV " + tok(cur.kvTokens) + "/" + tok(cur.nCtx) + " · RAM " + "%.1f".format(java.util.Locale.US, cur.ramMb / 1024.0) + " GB"
    Surface(
        shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.8f),
        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(14.dp)).clickable { open = !open }.animateContentSize()
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(line, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (open) 3 else 1, overflow = TextOverflow.Ellipsis)
            if (open) {
                val dev = engine.lastDeviceNote
                if (dev.isNotBlank()) Text(dev, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (engine.loadInfo.isNotBlank()) Text(engine.loadInfo, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (engine.templateInfo.isNotBlank()) Text(tr("聊天模板：", "Chat template: ") + engine.templateInfo, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                cur?.let {
                    Text(
                        tr("本轮提示词 ", "Prompt ") + it.promptTotal + " tok" + tr("，复用缓存 ", ", reused ") + it.reusedTokens + tr("，实际解码 ", ", decoded ") + it.promptTokens +
                            (if (it.trimmedMessages > 0) tr("；因超出上下文丢掉了 ", "; dropped ") + it.trimmedMessages + tr(" 条最旧消息", " oldest messages") else "") +
                            tr("；KV 占用约 ", "; KV ≈ ") + (it.kvBytesEstimate / 1048576) + " MB（" + tr("估算", "estimate") + "）",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** 栏内模型选择器：小号文字 + 旋转的箭头，点开切换面板。 */
@Composable
private fun ComposerModelChip(label: String, loading: Boolean, expanded: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val chevron by androidx.compose.animation.core.animateFloatAsState(if (expanded) 180f else 0f, androidx.compose.animation.core.tween(300), label = "chevron")
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        color = Color.Transparent,
        modifier = Modifier.animateContentSize()
    ) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (loading) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp)
            Text(label, style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
            Icon(Icons.Filled.ExpandMore, contentDescription = tr("切换模型", "Switch model"), modifier = Modifier.size(16.dp).rotate(chevron))
        }
    }
}

private enum class SendIcon { BUSY, STOP, SEND }

/**
 * 圆形发送按钮：可用/不可用之间 400ms 颜色渐变，图标用 200ms 交叉淡入（发送 / 停止 / 忙碌）。
 * 动效参数与结构改编自 Agora 的 ComposerSendButton（GPL-3.0）。
 */
@Composable
private fun ChatSendButton(isActionable: Boolean, isBusy: Boolean, showStop: Boolean, onClick: () -> Unit) {
    val icon = when {
        isBusy -> SendIcon.BUSY
        showStop -> SendIcon.STOP
        else -> SendIcon.SEND
    }
    val container by androidx.compose.animation.animateColorAsState(
        if (isActionable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        androidx.compose.animation.core.tween(400), label = "sendContainer"
    )
    val content by androidx.compose.animation.animateColorAsState(
        if (isActionable) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        androidx.compose.animation.core.tween(400), label = "sendContent"
    )
    Surface(
        onClick = onClick,
        enabled = isActionable && !isBusy,
        modifier = Modifier.size(48.dp),
        shape = androidx.compose.foundation.shape.CircleShape,
        color = container,
        contentColor = content
    ) {
        Box(contentAlignment = Alignment.Center) {
            androidx.compose.animation.Crossfade(
                targetState = icon,
                animationSpec = androidx.compose.animation.core.tween(200, easing = androidx.compose.animation.core.LinearEasing),
                label = "sendIcon"
            ) { shown ->
                when (shown) {
                    SendIcon.BUSY -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp, color = content)
                    SendIcon.STOP -> Icon(Icons.Filled.Stop, contentDescription = tr("停止", "Stop"), modifier = Modifier.size(24.dp))
                    SendIcon.SEND -> Icon(Icons.Filled.ArrowUpward, contentDescription = tr("发送", "Send"), modifier = Modifier.size(24.dp))
                }
            }
        }
    }
}

@Composable
private fun ChatEmptyState(mode: String, onPick: (String) -> Unit) {
    // 进入页面时算一次：同一次浏览里问候语不会跳
    val greeting = remember {
        Greeting.compute(java.time.LocalDateTime.now(), java.util.Locale.getDefault().toLanguageTag())
    }
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            greeting.headline,
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            greeting.subline,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(20.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val picks = listOf(
                tr("把这些标签整理成英文：银发 蓝眼 校服 窗边", "Clean up these tags: silver hair, blue eyes, uniform, window"),
                tr("扩写：1girl, silver hair, school uniform", "Expand: 1girl, silver hair, school uniform"),
                tr("给“雨夜街头的猫耳少女”写一组标签", "Write tags for “a catgirl on a rainy night street”")
            )
            picks.forEach { s ->
                AssistChip(onClick = { onPick(s) }, label = { Text(s, maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
        }
    }
}

/** 把模型输出拆成：思考过程 / 正文。支持 DeepSeek 式 reasoning（💭…分隔符）和 Qwen3 式 <think>…</think>。 */
private data class SplitReply(val thinking: String?, val answer: String, val thinkingDone: Boolean)

private fun splitReply(raw: String): SplitReply {
    if (raw.startsWith("💭 ")) {
        val rest = raw.removePrefix("💭 ")
        val i = rest.indexOf(OpenAiCompatEngine.THINK_END)
        return if (i < 0) SplitReply(rest.trim(), "", false)
        else SplitReply(rest.substring(0, i).trim(), rest.substring(i + 1).trim(), true)
    }
    val open = raw.indexOf("<think>")
    if (open >= 0) {
        val before = raw.substring(0, open)
        val after = raw.substring(open + 7)
        val close = after.indexOf("</think>")
        return if (close < 0) SplitReply(after.trim(), before.trim(), false)
        else SplitReply(after.substring(0, close).trim(), (before + after.substring(close + 8)).trim(), true)
    }
    return SplitReply(null, raw, true)
}

@Composable
private fun ChatImage(uriStr: String) {
    val context = LocalContext.current
    val bmp by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, uriStr) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val uri = android.net.Uri.parse(uriStr)
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }?.asImageBitmap()
            }.getOrNull()
        }
    }
    bmp?.let {
        androidx.compose.foundation.Image(
            bitmap = it, contentDescription = tr("发送的图片", "Sent image"),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = Modifier.widthIn(max = 240.dp).heightIn(max = 280.dp).clip(RoundedCornerShape(18.dp))
        )
    }
}

/** 可折叠的小卡片：标题一行，点开看详情（工具调用、思考都用它）。 */
@Composable
private fun FoldCard(
    icon: ImageVector, title: String, running: Boolean = false,
    container: Color, onContainer: Color,
    startExpanded: Boolean = false, content: @Composable () -> Unit
) {
    var expanded by remember { mutableStateOf(startExpanded) }
    val rot by androidx.compose.animation.core.animateFloatAsState(if (expanded) 180f else 0f, label = "foldArrow")
    Surface(color = container, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth().animateContentSize()) {
        Column {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).clickable { expanded = !expanded }.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (running) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = onContainer)
                else Icon(icon, null, tint = onContainer, modifier = Modifier.size(18.dp))
                Text(title, style = MaterialTheme.typography.labelLarge, color = onContainer, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Filled.ExpandMore, null, tint = onContainer, modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = rot })
            }
            if (expanded) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) { content() }
        }
    }
}

private fun toolArgOf(json: String, key: String): String? =
    runCatching { MiniJson.parse(json).asObject()?.get(key)?.let { if (it is Number) it.toString() else it as? String } }.getOrNull()?.takeIf { it.isNotBlank() }

/** 工具卡片的标题：正在调用…→已完成（和“思考”卡片同一风格）。 */
private fun toolTitle(m: ChatMessage): String {
    val running = m.toolState == ToolState.RUNNING
    val failed = m.toolState == ToolState.ERROR
    return when (m.title) {
        "web_search" -> when {
            running -> tr("正在调用搜索工具：", "Searching the web: ") + (toolArgOf(m.toolArgs, "query") ?: "")
            failed -> tr("搜索失败", "Search failed")
            else -> tr("已搜索 ", "Searched ") + m.hits.size + tr(" 条内容", " results")
        }
        "tag_image" -> {
            val model = toolArgOf(m.toolArgs, "model") ?: tr("当前反推模型", "current tagger")
            val th = toolArgOf(m.toolArgs, "threshold")?.let { " $it" } ?: ""
            when {
                running -> tr("正在调用 ", "Recognizing with ") + model + th + tr(" 识别", "")
                failed -> tr("识别失败", "Recognition failed")
                else -> tr("已用 ", "Recognized with ") + model + th + tr(" 识别", "")
            }
        }
        "image_search" -> when {
            running -> tr("正在搜索图片：", "Searching images: ") + (toolArgOf(m.toolArgs, "query") ?: "")
            failed -> tr("图片搜索失败", "Image search failed")
            else -> tr("已找到 ", "Found ") + m.hits.size + tr(" 张图片", " images")
        }
        "list_tagger_models" -> if (running) tr("正在查看反推模型列表", "Checking tagger models") else tr("已查看反推模型列表", "Checked tagger models")
        "get_history" -> if (running) tr("正在查看识别历史", "Reading recognition history") else tr("已读取识别历史", "Read recognition history")
        else -> (if (running) tr("正在调用 ", "Calling ") else tr("已调用 ", "Called ")) + m.title
    }
}

@Composable
private fun ToolCard(msg: ChatMessage) {
    val scheme = MaterialTheme.colorScheme
    val running = msg.toolState == ToolState.RUNNING
    val failed = msg.toolState == ToolState.ERROR
    var sheet by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val container = if (failed) scheme.errorContainer else scheme.secondaryContainer
    val onC = if (failed) scheme.onErrorContainer else scheme.onSecondaryContainer
    val icon = when (msg.title) { "web_search", "image_search" -> Icons.Filled.Search; "tag_image" -> Icons.Filled.AutoAwesome; "get_history" -> Icons.Filled.History; else -> Icons.Filled.Build }
    val opensSheet = msg.title == "web_search" && msg.hits.isNotEmpty()
    // 运行中标题呼吸闪动（类似 RikkaHub 的 shimmer），完成后静止
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "toolPulse").animateFloat(
        initialValue = 1f, targetValue = 0.45f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(800), androidx.compose.animation.core.RepeatMode.Reverse), label = "a"
    )
    Surface(color = container, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth().animateContentSize()) {
        Column {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                    .clickable(enabled = !running) { if (opensSheet) sheet = true else expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (running) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = onC)
                else Icon(icon, null, tint = onC, modifier = Modifier.size(18.dp))
                Text(toolTitle(msg), style = MaterialTheme.typography.labelLarge, color = onC, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).graphicsLayer { alpha = if (running) pulse.value else 1f }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!running) Icon(if (opensSheet) Icons.Filled.ChevronRight else Icons.Filled.ExpandMore, null, tint = onC, modifier = Modifier.size(20.dp))
            }
            if (expanded && !running) SelectionContainer {
                Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // 参数与结果分开显示：先看调用了什么，再看返回了什么
                    if (msg.toolArgs.isNotBlank() && msg.toolArgs != "{}") {
                        Text(tr("调用参数", "Arguments"), style = MaterialTheme.typography.labelSmall, color = onC.copy(alpha = 0.7f))
                        Surface(color = onC.copy(alpha = 0.08f), shape = RoundedCornerShape(12.dp)) {
                            Text(msg.toolArgs, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = onC, modifier = Modifier.fillMaxWidth().padding(10.dp))
                        }
                    }
                    Text(tr("返回结果", "Result"), style = MaterialTheme.typography.labelSmall, color = onC.copy(alpha = 0.7f))
                    Surface(color = onC.copy(alpha = 0.08f), shape = RoundedCornerShape(12.dp)) {
                        Text(msg.content.take(4000), style = MaterialTheme.typography.bodySmall, color = onC, modifier = Modifier.fillMaxWidth().padding(10.dp))
                    }
                }
            }
        }
    }
    if (sheet) SearchResultsSheet(toolArgOf(msg.toolArgs, "query").orEmpty(), msg.hits) { sheet = false }
}

/** 点“已搜索 N 条内容”弹出的来源列表（和 PocketPal 一样：标题、链接、摘要，点一下用浏览器打开）。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SearchResultsSheet(query: String, hits: List<SearchHit>, onDismiss: () -> Unit) {
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)) {
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Text(tr("搜索结果", "Search results"), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                if (query.isNotBlank()) Text(tr("已搜索：", "Searched: ") + query, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp, bottom = 8.dp))
            }
            items(hits.size) { i ->
                val h = hits[i]
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { runCatching { uriHandler.openUri(h.url) } }.padding(vertical = 10.dp, horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(h.url.substringAfter("://").substringBefore('/').removePrefix("www."), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                    Text("${i + 1}. ${h.title.ifBlank { h.url }}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(h.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (h.snippet.isNotBlank()) Text(h.snippet, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
            item { Spacer(Modifier.height(24.dp).navigationBarsPadding()) }
        }
    }
}

@Composable
private fun CopyButton(text: String) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var done by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(done) { if (done) { kotlinx.coroutines.delay(1500); done = false } }
    TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(text)); done = true }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
        Icon(if (done) Icons.Filled.Check else Icons.Filled.ContentCopy, null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(if (done) tr("已复制", "Copied") else tr("复制", "Copy"), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun ChatBubble(msg: ChatMessage, generating: Boolean, sources: List<SearchHit> = emptyList(), isLastReply: Boolean = false, onRegenerate: () -> Unit = {}, onEdit: (ChatMessage) -> Unit = {}) {
    val scheme = MaterialTheme.colorScheme
    when {
        msg.role == ChatRole.USER -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.widthIn(max = 300.dp)) {
                msg.imageUri?.let { ChatImage(it) }
                val shown = msg.displayText ?: msg.content
                if (shown.isNotBlank()) Surface(color = scheme.primary, shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp)) {
                    SelectionContainer {
                        Text(shown, color = scheme.onPrimary, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                    }
                }
                if (!generating && shown.isNotBlank()) {
                    TextButton(onClick = { onEdit(msg) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                        Icon(Icons.Filled.Edit, null, Modifier.size(14.dp)); Spacer(Modifier.width(4.dp))
                        Text(tr("编辑重发", "Edit & resend"), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        msg.kind == ChatKind.TOOL -> ToolCard(msg)

        msg.kind == ChatKind.THOUGHT -> FoldCard(Icons.Filled.Psychology, tr("思考", "Thinking"), running = generating && msg.content.isBlank(), container = scheme.surfaceVariant.copy(alpha = 0.6f), onContainer = scheme.onSurfaceVariant) {
            Text(msg.content.ifBlank { "…" }, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }

        msg.kind == ChatKind.ACTION -> FoldCard(Icons.Filled.Build, tr("调用工具", "Tool call") + " · " + msg.title, container = scheme.secondaryContainer, onContainer = scheme.onSecondaryContainer) {
            Text(msg.content, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = scheme.onSecondaryContainer)
        }

        msg.kind == ChatKind.OBSERVATION -> FoldCard(
            Icons.Filled.Search, tr("工具结果", "Tool result") + " · " + msg.title,
            container = if (msg.isError) scheme.errorContainer else scheme.tertiaryContainer,
            onContainer = if (msg.isError) scheme.onErrorContainer else scheme.onTertiaryContainer
        ) {
            SelectionContainer { Text(msg.content, style = MaterialTheme.typography.bodySmall, color = if (msg.isError) scheme.onErrorContainer else scheme.onTertiaryContainer) }
        }

        else -> {
            val parts = remember(msg.content) { splitReply(msg.content) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                if (parts.thinking != null && !msg.isError) {
                    FoldCard(
                        Icons.Filled.Psychology,
                        if (parts.thinkingDone) tr("思考过程", "Thought process") else tr("思考中…", "Thinking…"),
                        running = generating && !parts.thinkingDone,
                        container = scheme.surfaceVariant.copy(alpha = 0.6f), onContainer = scheme.onSurfaceVariant
                    ) {
                        Text(parts.thinking, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
                if (parts.answer.isNotEmpty() || msg.isError || (parts.thinking == null && generating)) {
                    BubbleCard(if (msg.isError) scheme.errorContainer else androidx.compose.ui.graphics.Color.Transparent, flat = !msg.isError) {
                        val body: @Composable () -> Unit = {
                            val textColor = if (msg.isError) scheme.onErrorContainer else scheme.onSurface
                            // 必须包一层 Column：SelectionContainer 会把多个子项叠在同一位置，文字和图片就会互相盖住
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                if (parts.answer.isEmpty() && generating) Text("…", color = textColor)
                                else splitImages(parts.answer).forEach { seg ->
                                    when (seg) {
                                        is AnswerSeg.Text -> if (seg.s.isNotBlank()) Text(citeStyled(seg.s, sources.size, scheme.primary), color = textColor)
                                        is AnswerSeg.Img -> WebImage(seg.url, seg.alt)
                                    }
                                }
                            }
                        }
                        if (generating) body() else SelectionContainer { body() }
                    }
                }
                // 正文里引用到的来源（[1] [2]…）：点一下用浏览器打开
                if (!msg.isError && sources.isNotEmpty()) {
                    val cited = Regex("\\[(\\d{1,2})]").findAll(parts.answer).map { it.groupValues[1].toInt() }.filter { it in 1..sources.size }.distinct().sorted().toList()
                    if (cited.isNotEmpty()) {
                        val uri = androidx.compose.ui.platform.LocalUriHandler.current
                        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            cited.forEach { n ->
                                val h = sources[n - 1]
                                androidx.compose.material3.AssistChip(
                                    onClick = { runCatching { uri.openUri(h.url) } },
                                    label = { Text("$n  " + h.url.substringAfter("://").substringBefore('/').removePrefix("www."), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }
                }
                // 一键复制（只复制正文，不含思考过程）
                if (!generating && !msg.isError && parts.answer.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CopyButton(parts.answer)
                        if (isLastReply) TextButton(onClick = onRegenerate, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                            Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp))
                            Text(tr("重新生成", "Regenerate"), style = MaterialTheme.typography.labelMedium)
                        }
                        val st = msg.stats.split("|")
                        if (st.size >= 2) Text(
                            (if (st.size >= 3) st[2] else tr("首字 ", "TTFT ") + st[0] + (if (st[1] != "-") " · " + st[1] + tr(" 字/秒", " chars/s") else "")),
                            style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private sealed interface AnswerSeg {
    data class Text(val s: String) : AnswerSeg
    data class Img(val alt: String, val url: String) : AnswerSeg
}

private val MD_IMAGE = Regex("!\\[([^\\]]*)]\\((https?://[^)\\s]+)\\)")

/** 把回答按 Markdown 图片 ![描述](地址) 切成“文字 / 图片”。 */
private fun splitImages(text: String): List<AnswerSeg> {
    val out = ArrayList<AnswerSeg>(); var last = 0
    for (m in MD_IMAGE.findAll(text)) {
        if (m.range.first > last) out += AnswerSeg.Text(text.substring(last, m.range.first).trim('\n'))
        out += AnswerSeg.Img(m.groupValues[1], m.groupValues[2]); last = m.range.last + 1
    }
    if (last < text.length) out += AnswerSeg.Text(text.substring(last).trim('\n'))
    return out
}

/** 把 [1] 这样的来源角标显示成醒目的上标。 */
private fun citeStyled(text: String, max: Int, color: androidx.compose.ui.graphics.Color): androidx.compose.ui.text.AnnotatedString =
    androidx.compose.ui.text.buildAnnotatedString {
        var last = 0
        if (max > 0) for (m in Regex("\\[(\\d{1,2})]").findAll(text)) {
            val n = m.groupValues[1].toInt(); if (n !in 1..max) continue
            append(text.substring(last, m.range.first))
            pushStyle(androidx.compose.ui.text.SpanStyle(color = color, fontWeight = FontWeight.Bold, fontSize = androidx.compose.ui.unit.TextUnit(0.75f, androidx.compose.ui.unit.TextUnitType.Em), baselineShift = androidx.compose.ui.text.style.BaselineShift.Superscript))
            append("[$n]"); pop(); last = m.range.last + 1
        }
        append(text.substring(last))
    }

/** 回答里的网络图片（AI 用图片搜索找来的）。点一下用浏览器打开原图。 */
@Composable
private fun WebImage(url: String, alt: String) {
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    coil.compose.AsyncImage(
        model = url, contentDescription = alt,
        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
        modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).clip(RoundedCornerShape(16.dp)).clickable { runCatching { uri.openUri(url) } }
    )
}

@Composable
private fun BubbleCard(
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    flat: Boolean = false,
    content: @Composable () -> Unit
) {
    Surface(color = color, shape = RoundedCornerShape(24.dp), modifier = modifier.fillMaxWidth()) { // 不对气泡高度做动画：流式输出每个字都会触发，会卡顿且看不到逐字打出
        Column(Modifier.padding(horizontal = if (flat) 2.dp else 14.dp, vertical = if (flat) 4.dp else 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            content()
        }
    }
}

// ───────────────────────── 模型页：切换条 ─────────────────────────

@Composable
fun ModelSectionSwitch() {
    Segmented(
        options = listOf(0 to tr("反推模型", "Tagger models"), 1 to tr("GGUF 对话模型", "GGUF chat models")),
        selected = ChatSession.modelSection,
        onSelect = { ChatSession.modelSection = it }
    )
}

// ───────────────────────── 模型页：GGUF 区块（放在外层滚动容器里，所以不用 LazyColumn） ─────────────────────────

@Composable
fun GgufHubSection() {
    val context = LocalContext.current
    val hub = remember { ChatSession.hub(context) }
    val view = LocalView.current
    DisposableEffect(hub.downloading) {
        view.keepScreenOn = hub.downloading
        onDispose { view.keepScreenOn = false }
    }

    // 按用途分三组：先是最常用的“本地模型”，再是“运行设置”，最后是“接口与联网”
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (hub.downloading || hub.downloadMessage != null) DownloadStatusCard(hub)
        GroupHeader(tr("本地模型", "Local models"))
        LocalModelsCard(hub)
        if (hub.selectedRepo != null) RepoDetailCard(hub) else SearchCard(hub)
        GroupHeader(tr("运行设置", "Runtime"))
        DeviceCard()
        ContextCard()
        LlamaAdvancedCard()
        ThreadsCard()
        GroupHeader(tr("接口与联网", "API & web"))
        BackendCard()
        WebSearchCard()
    }
}

/** 分组小标题：M3 的 label 样式 + 主色，卡片之间有清晰的层级。 */
@Composable
private fun GroupHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 8.dp, top = 10.dp)
    )
}

@Composable
private fun DownloadStatusCard(hub: GgufHub) {
    SectionCard(if (hub.downloading) tr("正在下载", "Downloading") else tr("下载结果", "Download result"), Icons.Filled.CloudDownload) {
        if (hub.downloading) {
            val p = hub.progress
            Text(hub.downloadLabel, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (p != null && p.total > 0) {
                LinearProgressIndicator(progress = { (p.received.toFloat() / p.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                val speed = if (p.bytesPerSecond > 0) "  ${GgufDownloader.formatBytes(p.bytesPerSecond)}/s" else ""
                Text(
                    "${p.fileIndex}/${p.fileCount}  ${GgufDownloader.formatBytes(p.received)} / ${GgufDownloader.formatBytes(p.total)}$speed",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            OutlinedButton(onClick = { hub.cancelDownload() }, enabled = !hub.pausing) {
                Text(if (hub.pausing) tr("正在暂停…", "Pausing…") else tr("暂停", "Pause"))
            }
        } else {
            Text(hub.downloadMessage.orEmpty(), style = MaterialTheme.typography.bodyMedium)
            if (hub.canResume) {
                FilledTonalButton(onClick = { hub.resume() }) { Text(tr("继续下载", "Resume")) }
            }
        }
    }
}

@Composable
private fun BackendCard() {
    val context = LocalContext.current
    var url by remember { mutableStateOf(LlmPrefs.baseUrl(context)) }
    var key by remember { mutableStateOf(LlmPrefs.apiKey(context)) }
    var model by remember { mutableStateOf(LlmPrefs.model(context)) }
    var saved by remember { mutableStateOf<String?>(null) }
    var profiles by remember { mutableStateOf(ApiImport.profiles(context)) }
    var candidates by remember { mutableStateOf<List<ApiProfile>?>(null) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    fun apply(p: ApiProfile) { url = p.baseUrl; key = p.apiKey; if (p.model.isNotBlank()) model = p.model; saved = null }

    val zipPicker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val list = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)!!.use { ApiImport.fromBackupZip(it) } }.getOrDefault(emptyList())
            }
            if (list.isEmpty()) saved = tr("没有在这个备份里找到可导入的接口（支持 Cherry Studio / RikkaHub 的备份 zip）", "No importable endpoints found (Cherry Studio / RikkaHub backup zip supported)")
            else candidates = list
        }
    }

    candidates?.let { list ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { candidates = null },
            title = { Text(tr("选择要导入的接口", "Choose endpoints to import")) },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.heightIn(max = 360.dp)) {
                    items(list.size) { i ->
                        val c = list[i]
                        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().clickable { apply(c); ApiImport.save(context, c); profiles = ApiImport.profiles(context); candidates = null }) {
                            Column(Modifier.padding(12.dp)) {
                                Text(c.name, style = MaterialTheme.typography.titleSmall)
                                Text(c.baseUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (c.model.isNotBlank()) Text(c.model, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { list.forEach { ApiImport.save(context, it) }; profiles = ApiImport.profiles(context); candidates = null; saved = tr("✅ 已全部存为接口方案", "✅ All saved as profiles") }) { Text(tr("全部导入", "Import all")) }
            },
            dismissButton = { TextButton(onClick = { candidates = null }) { Text(tr("取消", "Cancel")) } }
        )
    }

    SectionCard(tr("对话 API 后端", "Chat API backend"), Icons.Filled.Chat) {
        Text(
            tr(
                "填任意 OpenAI 兼容接口：电脑或另一台手机上的 llama-server、Ollama、LM Studio，或云端 API。",
                "Any OpenAI-compatible endpoint: llama-server, Ollama, LM Studio, or a cloud API."
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (profiles.isNotEmpty()) {
            Text(tr("已保存的接口方案（点一下切换）", "Saved profiles (tap to switch)"), style = MaterialTheme.typography.labelLarge)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                profiles.forEach { p ->
                    androidx.compose.material3.InputChip(
                        selected = p.baseUrl == url.trim() && p.apiKey == key.trim(),
                        onClick = { apply(p) },
                        label = { Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = { Icon(Icons.Filled.Close, tr("删除", "Delete"), Modifier.size(16.dp).clickable { ApiImport.delete(context, p); profiles = ApiImport.profiles(context) }) }
                    )
                }
            }
        }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            androidx.compose.material3.AssistChip(onClick = {
                val p = ApiImport.parseSmart(clipboard.getText()?.text.orEmpty())
                if (p == null) saved = tr("剪贴板里没有认出接口地址。可以复制一段含 https://… 和 sk-… 的文字再试", "No endpoint found in the clipboard. Copy text containing https://… and sk-… and try again")
                else { apply(p); saved = tr("✅ 已从剪贴板识别，确认后点保存", "✅ Detected from clipboard — check and Save") }
            }, label = { Text(tr("智能粘贴", "Smart paste")) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null, Modifier.size(16.dp)) })
            androidx.compose.material3.AssistChip(onClick = { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                label = { Text(tr("导入 Cherry / RikkaHub 备份", "Import Cherry / RikkaHub backup")) }, leadingIcon = { Icon(Icons.Filled.FileOpen, null, Modifier.size(16.dp)) })
        }
        OutlinedTextField(
            value = url, onValueChange = { url = it; saved = null }, singleLine = true,
            label = { Text(tr("接口地址", "Base URL")) },
            placeholder = { Text("http://192.168.1.5:8080/v1") },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = model, onValueChange = { model = it; saved = null }, singleLine = true,
            label = { Text(tr("模型名（可留空）", "Model name (optional)")) },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = key, onValueChange = { key = it; saved = null }, singleLine = true,
            label = { Text("API Key") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val norm = if (url.isBlank()) "" else ApiImport.normalizeBaseUrl(url)
                url = norm
                LlmPrefs.putString(context, "base_url", norm)
                LlmPrefs.putString(context, "model", model.trim())
                LlmPrefs.putString(context, "api_key", key.trim())
                ChatSession.refreshReady(context)
                saved = if (norm.isNotBlank()) tr("✅ 已保存，在【对话】页切到 API 就能用", "✅ Saved. Switch to API in Chat")
                else tr("已清除后端配置", "Backend cleared")
            }) { Text(tr("保存", "Save")) }
            androidx.compose.material3.OutlinedButton(enabled = url.isNotBlank(), onClick = {
                val norm = ApiImport.normalizeBaseUrl(url)
                ApiImport.save(context, ApiProfile(ApiImport.parseSmart(norm)?.name ?: norm.substringAfter("://").substringBefore('/'), norm, key.trim(), model.trim()))
                profiles = ApiImport.profiles(context)
                saved = tr("✅ 已存为接口方案", "✅ Saved as a profile")
            }) { Text(tr("存为方案", "Save as profile")) }
        }
        saved?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Text(
            tr(
                "提示：Key 只会发送给上面填的地址，并保存在本机。局域网 http 地址可以直接使用。",
                "Note: the key is only sent to the address above and stored on this device."
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ContextCard() {
    val context = LocalContext.current
    var ctx by remember { mutableStateOf(LlmPrefs.contextSize(context)) }
    var hist by remember { mutableStateOf(LlmPrefs.historyLimit(context)) }
    SectionCard(tr("对话上下文", "Chat context"), Icons.Filled.History) {
        Text(tr("记住最近几条消息", "Messages remembered"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Segmented(
            options = listOf(6, 12, 24, 48, 100).map { it to it.toString() },
            selected = hist,
            onSelect = { hist = it; LlmPrefs.setHistoryLimit(context, it) }
        )
        Text(tr("本地模型上下文长度（token）", "Local model context length (tokens)"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Segmented(
            options = listOf(2048, 4096, 8192, 16384).map { it to (if (it >= 1024) "${it / 1024}K" else "$it") },
            selected = ctx,
            onSelect = { ctx = it; LlmPrefs.setContextSize(context, it) }
        )
        Text(
            tr("上下文越长，模型能记得越多，但更占内存、也更慢；改动在下次加载本地模型时生效。聊天里的记录超过上限，最早的会先被忘掉。", "A longer context remembers more but uses more memory and is slower; changes apply the next time a local model loads. When the chat exceeds the limit, the oldest messages are dropped first."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LlamaAdvancedCard() {
    val context = LocalContext.current
    fun edit(f: android.content.SharedPreferences.Editor.() -> Unit) = context.getSharedPreferences("llm_prefs", Context.MODE_PRIVATE).edit().apply(f).apply()
    var gpu by remember { mutableStateOf(LlmPrefs.gpuLayers(context)) }
    var mmap by remember { mutableStateOf(LlmPrefs.mmap(context)) }
    var mlock by remember { mutableStateOf(LlmPrefs.mlock(context)) }
    var repack by remember { mutableStateOf(LlmPrefs.repack(context)) }
    var topK by remember { mutableStateOf(LlmPrefs.topK(context)) }
    var pen by remember { mutableStateOf(LlmPrefs.repeatPenalty(context)) }
    var kvq by remember { mutableStateOf(LlmPrefs.kvQuant(context)) }
    var minP by remember { mutableStateOf(LlmPrefs.minP(context)) }
    var idle by remember { mutableStateOf(LlmPrefs.idleUnloadMin(context)) }
    var monitor by remember { mutableStateOf(LlmPrefs.showMonitor(context)) }
    @Composable fun SwitchRow(title: String, sub: String, v: Boolean, on: (Boolean) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            androidx.compose.material3.Switch(checked = v, onCheckedChange = on)
        }
    }
    SectionCard(tr("本地推理高级设置", "Local inference (advanced)"), Icons.Filled.Memory) {
        Text(tr("GPU 层数（放到加速设备上的层数）", "GPU layers (offloaded to the accelerator)"), style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf(-1 to tr("自动", "Auto"), 0 to "0", 12 to "12", 24 to "24", 99 to tr("全部", "All")),
            selected = gpu, onSelect = { gpu = it; edit { putInt("gpu_layers", it) } }
        )
        SwitchRow(tr("内存映射 (mmap)", "Memory-map (mmap)"), tr("按需读取模型文件，加载更快、省内存；个别机型需关闭", "Reads the model on demand: faster load, less RAM; turn off if a device misbehaves"), mmap) { mmap = it; edit { putBoolean("load_mmap", it) } }
        SwitchRow(tr("内存锁定 (mlock)", "Lock memory (mlock)"), tr("把模型锁在内存里不被换出，更流畅；内存紧张时可能被系统杀掉", "Keeps the model resident for smoother speed; may get the app killed when RAM is tight"), mlock) { mlock = it; edit { putBoolean("load_mlock", it) } }
        SwitchRow(tr("启用权重重新打包", "Weight repacking"), tr("CPU 上把量化权重重排成更快的布局，通常更快；改动在下次加载模型时生效", "Repacks quantized weights for faster CPU kernels; applies when the model is next loaded"), repack) { repack = it; edit { putBoolean("repack", it) } }
        Text(tr("重复惩罚", "Repeat penalty"), style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf(1.0f to tr("关", "Off"), 1.05f to "1.05", 1.1f to "1.1", 1.15f to "1.15", 1.2f to "1.2"),
            selected = pen, onSelect = { pen = it; edit { putFloat("repeat_penalty", it) } }
        )
        Text("Top-K", style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf(20 to "20", 40 to "40", 64 to "64", 100 to "100"),
            selected = topK, onSelect = { topK = it; edit { putInt("top_k", it) } }
        )
        Text("Min-P", style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf(0f to tr("关", "Off"), 0.05f to "0.05", 0.1f to "0.1"),
            selected = minP, onSelect = { minP = it; edit { putFloat("min_p", it) } }
        )
        Text(tr("KV 缓存量化", "KV cache quantization"), style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf(0 to "F16", 1 to "Q8_0", 2 to "Q4_0"),
            selected = kvq, onSelect = { kvq = it; edit { putInt("kv_quant", it) } }
        )
        Text(
            tr("省内存、能放更长上下文。只在 CPU / Vulkan 后端生效，OpenCL 和 NPU 会自动用 F16；设备或模型不兼容时也会自动退回 F16。",
                "Saves memory for longer contexts. Works on CPU / Vulkan only; OpenCL and NPU use F16, and an incompatible device or model falls back to F16 automatically."),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(tr("闲置自动卸载模型", "Unload model when idle"), style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf(0 to tr("关", "Off"), 5 to tr("5 分钟", "5 min"), 10 to tr("10 分钟", "10 min"), 30 to tr("30 分钟", "30 min")),
            selected = idle, onSelect = { idle = it; edit { putInt("idle_unload_min", it) } }
        )
        SwitchRow(tr("显示推理监控", "Show inference monitor"), tr("在对话页顶部显示提示词处理 / 生成速度、KV 缓存和内存占用", "Shows prompt / generation speed, KV cache and RAM at the top of the chat"), monitor) { monitor = it; edit { putBoolean("show_monitor", it) } }
        Text(
            tr("以上设置在下次加载本地模型时生效；不确定就保持默认。", "These apply the next time a local model is loaded; keep the defaults if unsure."),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ThreadsCard() {
    val context = LocalContext.current
    val max = remember { DeviceTier.maxThreads(context) }
    val cores = remember { DeviceTier.cores() }
    val ram = remember { DeviceTier.ramGb(context) }
    var chosen by remember { mutableStateOf(LlmPrefs.dlThreads(context)) }
    SectionCard(tr("下载线程", "Download threads"), Icons.Filled.CloudDownload) {
        val options = if (max >= 8) listOf(8, 16, 24) else listOf(4)
        Segmented(
            options = options.map { it to "${it}x" },
            selected = chosen,
            onSelect = { chosen = it; LlmPrefs.setDlThreads(context, it) },
            isEnabled = { it <= max }
        )
        Text(
            tr("核心 / 内存", "Cores / RAM") + ": $cores · ${"%.1f".format(ram)} GB · ≤${max}x\n" +
                tr("线程越多越快，但可能被镜像站限速；下载出错就调低一档。", "More threads is faster but mirrors may throttle; lower it if downloads fail."),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun DeviceCard() {
    val context = LocalContext.current
    var device by remember { mutableStateOf(LlmPrefs.device(context)) }
    SectionCard(tr("推理设备（本地模型）", "Inference device (local)"), Icons.Filled.Settings) {
        Segmented(
            options = listOf("auto" to tr("自动", "Auto"), "cpu" to "CPU", "gpu" to "GPU", "npu" to "NPU"),
            selected = device,
            onSelect = { device = it; LlmPrefs.putString(context, "device", it) }
        )
        Text(
            tr("本机引擎是 llama.cpp。检测到的设备：", "On-device engine: llama.cpp. Detected devices: ") + (ChatSession.llamaEngine(context).let { LlamaNative.deviceSummary() }) +
                tr("。GPU 优先用 OpenCL（Adreno），否则 Vulkan；NPU 是高通 Hexagon，按 llama.cpp 的限制只支持 Q4_0 / Q8_0 量化；其他量化会自动切换到 OpenCL（同样只支持这两种时再回落 CPU）。", ". GPU prefers OpenCL (Adreno), otherwise Vulkan; NPU is Qualcomm Hexagon, per llama.cpp it only supports Q4_0 / Q8_0 quantization; other quantizations switch to OpenCL automatically, and to CPU when that is unsupported too."),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun WebSearchCard() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(LlmPrefs.searchEnabled(context)) }
    var provider by remember { mutableStateOf(LlmPrefs.searchProvider(context)) }
    var key by remember(provider) { mutableStateOf(LlmPrefs.searchKey(context, provider)) }
    var count by remember { mutableStateOf(LlmPrefs.searchCount(context)) }
    SectionCard(tr("联网搜索", "Web search"), Icons.Filled.Search) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("允许 AI 联网搜索（你要求或 AI 需要时才搜）", "Allow AI to search the web (only when asked or needed)"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(checked = enabled, onCheckedChange = { enabled = it; LlmPrefs.setSearchEnabled(context, it) })
        }
        Segmented(
            options = SearchProvider.values().map { it.id to it.label },
            selected = provider.id,
            onSelect = { provider = SearchProvider.fromId(it); LlmPrefs.putString(context, "search_provider", it) }
        )
        if (provider == SearchProvider.BING || provider == SearchProvider.DDG) {
            Text(if (provider == SearchProvider.BING) tr("Bing 不需要 API Key，国内可直接使用。", "Bing needs no API key and works out of the box.") else tr("DuckDuckGo 不需要 API Key，直接可用（国内多半连不上）。", "DuckDuckGo needs no API key and works out of the box."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            OutlinedTextField(
                value = key, onValueChange = { key = it; LlmPrefs.putString(context, "search_key_${provider.id}", it.trim()) },
                label = { Text(if (provider.needsKey) "${provider.label} API Key" else tr("API Key（可留空）", "API Key (optional)")) },
                singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()
            )
            if (!provider.needsKey) Text(tr("留空时使用 You.com 官方免费端点，无需注册。", "Leave empty to use You.com's official free endpoint (no sign-up)."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Segmented(
            options = listOf(3, 5, 8).map { it.toString() to tr("$it 条", "$it results") },
            selected = count.toString(),
            onSelect = { count = it.toInt(); LlmPrefsSetCount(context, count) }
        )
    }
}

private fun LlmPrefsSetCount(c: Context, n: Int) { c.getSharedPreferences("llm_prefs", Context.MODE_PRIVATE).edit().putInt("search_count", n).apply() }

@Composable
private fun SearchCard(hub: GgufHub) {
    SectionCard(tr("搜索并下载 GGUF 模型", "Search & download GGUF"), Icons.Filled.Search) {
        Segmented(
            options = listOf(
                HfSource.HF_MIRROR to tr("hf-mirror 镜像", "hf-mirror"),
                HfSource.HUGGING_FACE to "Hugging Face"
            ),
            selected = hub.source,
            onSelect = { hub.changeSource(it) }
        )
        OutlinedTextField(
            value = hub.tagInput, onValueChange = { hub.tagInput = it }, singleLine = true,
            label = { Text(tr("标签（空格或逗号分隔）", "Tags (space or comma separated)")) },
            modifier = Modifier.fillMaxWidth()
        )
        val selected = HfApi.parseTagInput(hub.tagInput)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HfApi.SUGGESTED_TAGS.forEach { t ->
                FilterChip(selected = t in selected, onClick = { hub.toggleTag(t) }, label = { Text(t) })
            }
        }
        OutlinedTextField(
            value = hub.keyword, onValueChange = { hub.keyword = it }, singleLine = true,
            label = { Text(tr("关键词（可选）", "Keyword (optional)")) },
            modifier = Modifier.fillMaxWidth()
        )
        Segmented(
            options = listOf(
                HfSort.DOWNLOADS to tr("下载量", "Downloads"),
                HfSort.LIKES to tr("点赞", "Likes"),
                HfSort.RECENT to tr("最新", "Recent")
            ),
            selected = hub.sort,
            onSelect = { hub.sort = it }
        )
        Button(onClick = { hub.search() }, enabled = !hub.searching, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(if (hub.searching) tr("搜索中…", "Searching…") else tr("搜索", "Search"))
        }
        hub.searchError?.let { Text("❌ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (hub.searched && hub.results.isEmpty() && hub.searchError == null && !hub.searching) {
            Text(tr("没有找到，换个标签或关键词试试", "Nothing found. Try other tags or keywords"), style = MaterialTheme.typography.bodySmall)
        }
        hub.results.forEach { m ->
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable { hub.openRepo(m) }
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(m.id, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "⬇ ${m.downloads}   ♥ ${m.likes}" + if (m.gated) tr("   🔒 需登录", "   🔒 gated") else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (m.shownTags.isNotEmpty()) {
                        Text(
                            m.shownTags.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        if (hub.hasMore) {
            OutlinedButton(onClick = { hub.loadMore() }, enabled = !hub.searching, modifier = Modifier.fillMaxWidth()) {
                Text(tr("加载更多", "Load more"))
            }
        }
    }
}

@Composable
private fun RepoDetailCard(hub: GgufHub) {
    val repo = hub.selectedRepo ?: return
    SectionCard(repo.id) {
        TextButton(onClick = { hub.closeRepo() }) { Text(tr("← 返回搜索结果", "← Back to results")) }
        if (repo.gated) {
            Text(
                tr("这个仓库需要登录并同意协议，直接下载可能会失败（403）。", "This repo is gated; downloading may fail with 403."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        if (hub.variantsLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        hub.variantsError?.let { Text("❌ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        val list = hub.variants
        if (list != null && list.isEmpty()) Text(tr("这个仓库里没有可用的 GGUF 文件", "No usable GGUF files in this repo"))
        list?.forEach { v ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    Text(v.label, fontWeight = FontWeight.Bold)
                    Text(
                        GgufDownloader.formatBytes(v.totalBytes) + if (v.isSharded) tr("（%d 个分片）", " (%d shards)").format(v.files.size) else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FilledTonalButton(onClick = { hub.download(repo.id, v) }, enabled = !hub.downloading) {
                    Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(4.dp))
                    Text(tr("下载", "Get"))
                }
            }
        }
    }
}

@Composable
private fun LocalModelsCard(hub: GgufHub) {
    val context = LocalContext.current
    var toDelete by remember { mutableStateOf<LocalGguf?>(null) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) hub.importUri(context, uri)
    }
    SectionCard(tr("已下载 / 已导入", "Downloaded / imported"), Icons.Filled.FileOpen) {
        OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }, enabled = !hub.importing) {
            Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(tr("导入 .gguf 文件", "Import .gguf file"))
        }
        hub.importMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        val models = hub.local.filter { it.isLoadable }
        if (models.isEmpty()) {
            Text(tr("还没有模型", "No models yet"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        models.forEach { m ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(m.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        GgufDownloader.formatBytes(m.sizeBytes) + "  ·  " + (if (m.repoId.isEmpty()) tr("手动导入", "imported") else m.repoId),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { toDelete = m }) { Icon(Icons.Filled.Delete, contentDescription = tr("删除", "Delete")) }
            }
        }
    }
    toDelete?.let { m ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text(tr("删除这个模型？", "Delete this model?")) },
            text = { Text(m.name) },
            confirmButton = { TextButton(onClick = { hub.delete(m); toDelete = null }) { Text(tr("删除", "Delete")) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text(tr("取消", "Cancel")) } }
        )
    }
}

/** 首页顶部的快捷入口。 */
@Composable
fun HomeQuickActions(onChat: () -> Unit, onModels: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FilledTonalButton(onClick = onChat, shape = RoundedCornerShape(26.dp), modifier = Modifier.weight(1f).pressScale()) {
            Icon(Icons.Filled.Chat, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(tr("对话", "Chat"))
        }
        FilledTonalButton(onClick = onModels, shape = RoundedCornerShape(26.dp), modifier = Modifier.weight(1f).pressScale()) {
            Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(tr("下载 GGUF", "Get GGUF"))
        }
    }
}


// ───────────────────────── 模型切换面板（本地 GGUF 与 API 共存） ─────────────────────────

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ModelSwitcherSheet(onDismiss: () -> Unit, onOpenModels: () -> Unit) {
    val context = LocalContext.current
    val sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var tab by remember { mutableStateOf(if (ChatSession.mode == "api") "api" else "local") }
    val locals = remember { ChatSession.hub(context).library.list().filter { it.isLoadable && it.isChat }.sortedBy { it.name.lowercase() } }
    var apiModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var apiError by remember { mutableStateOf<String?>(null) }
    var apiLoading by remember { mutableStateOf(false) }
    val device = remember { mutableStateOf(LlmPrefs.device(context)) }
    var searchSrc by remember { mutableStateOf(LlmPrefs.searchSource(context)) }
    var editing by remember { mutableStateOf<PromptPreset?>(null) }
    var refresh by remember { mutableStateOf(0) }

    editing?.let { cur ->
        PromptEditDialog(cur, onDismiss = { editing = null }) { saved ->
            PromptStore.upsert(context, saved); editing = null; refresh++
        }
    }

    LaunchedEffect(tab) {
        if (tab == "api" && LlmPrefs.baseUrl(context).isNotBlank()) {
            apiLoading = true
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                OpenAiCompatEngine.listModels(LlmPrefs.baseUrl(context), LlmPrefs.apiKey(context))
            }
            apiModels = r.getOrDefault(emptyList())
            apiError = r.exceptionOrNull()?.message
            apiLoading = false
        }
    }

    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Segmented(
                options = listOf("local" to tr("本地", "Local"), "api" to "API", "prompt" to tr("提示词", "Prompts")),
                selected = tab,
                onSelect = { tab = it }
            )
            androidx.compose.animation.AnimatedContent(targetState = tab to refresh, label = "switcher-tab") { (t, _) ->
                LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (t == "prompt") {
                        promptTabItems(context, onEdit = { editing = it }) { refresh++ }
                    } else if (t == "local") {
                        items(locals, key = { it.file.absolutePath }) { m ->
                            SwitcherRow(
                                title = m.name.removeSuffix(".gguf"),
                                subtitle = listOfNotNull(m.quant, GgufDownloader.formatBytes(m.sizeBytes), m.repoId.takeIf { it.isNotBlank() }, if (m.hasVision) tr("👁 自带视觉", "👁 vision") else null).joinToString(" · "),
                                selected = ChatSession.mode == "gguf" && LlmPrefs.activeGguf(context) == m.file.absolutePath,
                                onClick = { ChatSession.selectGguf(context, m.file); onDismiss() }
                            )
                        }
                        if (locals.isEmpty()) item {
                            Text(tr("还没有下载过 GGUF 模型。", "No GGUF models downloaded yet."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
                        }
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                                Text(tr("推理设备", "Inference device"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Segmented(
                                    options = listOf("auto" to tr("自动", "Auto"), "cpu" to "CPU", "gpu" to "GPU", "npu" to "NPU"),
                                    selected = device.value,
                                    onSelect = { device.value = it; LlmPrefs.putString(context, "device", it) }
                                )
                                Text(
                                    tr("设备改动在下次加载模型时生效。NPU 只支持 Q4_0 / Q8_0 量化，其他量化会自动切换到 OpenCL，不支持再用 CPU。", "Device changes apply the next time a model loads. NPU only supports Q4_0 / Q8_0; other quantizations switch to OpenCL automatically, then CPU."),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(onClick = onOpenModels, modifier = Modifier.fillMaxWidth()) {
                                    Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(tr("去下载更多模型", "Download more models"))
                                }
                            }
                        }
                    } else {
                        val base = LlmPrefs.baseUrl(context)
                        if (base.isBlank()) item {
                            Text(tr("还没有配置 API 地址。", "No API address configured yet."), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(8.dp))
                        } else {
                            item {
                                Text(HfApi.hostOf(base).ifEmpty { base }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
                            }
                            item {
                                // 联网搜索来源：自动识别该 API 模型有没有官方搜索，不支持就禁用
                                val official = OfficialSearch.provider(base, LlmPrefs.model(context))
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                                    Text(tr("联网搜索来源", "Web search source"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Segmented(
                                        options = listOf("api" to tr("API 搜索", "App search"), "official" to tr("官方搜索", "Official")),
                                        selected = if (official == null) "api" else searchSrc,
                                        onSelect = { searchSrc = it; LlmPrefs.putString(context, "search_source", it) },
                                        isEnabled = { it != "official" || official != null }
                                    )
                                    Text(
                                        if (official != null) tr("检测到该模型支持官方搜索：$official。选“官方搜索”则由模型厂商自己联网。", "Official search detected: $official.")
                                        else tr("该模型未检测到官方搜索，只能用“API 搜索”（需在模型页开启联网搜索）。", "No official search detected for this model; only app search is available."),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            if (apiLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp)) }
                            val current = LlmPrefs.model(context)
                            val names = (listOf(current).filter { it.isNotBlank() } + apiModels).distinct()
                            items(names, key = { it }) { n ->
                                SwitcherRow(
                                    title = n, subtitle = null,
                                    selected = ChatSession.mode == "api" && n == current,
                                    onClick = { ChatSession.selectApiModel(context, n); onDismiss() }
                                )
                            }
                            apiError?.let { e ->
                                item { Text(tr("读取模型列表失败：", "Could not list models: ") + e, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp)) }
                            }
                        }
                        item {
                            OutlinedButton(onClick = onOpenModels, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                                Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(tr("配置 API", "Configure API"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitcherRow(title: String, subtitle: String?, selected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val bg by androidx.compose.animation.animateColorAsState(
        if (selected) scheme.primary.copy(alpha = 0.14f) else scheme.surface.copy(alpha = (LocalCardOpacity.current * 0.96f).coerceIn(0f, 1f)), label = "row-bg"
    )
    Surface(onClick = onClick, shape = RoundedCornerShape(24.dp), color = bg, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            androidx.compose.animation.AnimatedVisibility(visible = selected) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = scheme.primary)
            }
        }
    }
}


// ───────────────────────── 提示词预设（可多条并存） ─────────────────────────

private fun androidx.compose.foundation.lazy.LazyListScope.promptTabItems(
    context: Context,
    onEdit: (PromptPreset) -> Unit,
    onChanged: () -> Unit
) {
    item {
        // 读取放在 item 里，refresh 触发重组后能拿到最新数据
        val items = PromptStore.list(context)
        val active = PromptStore.activeId(context)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                tr("提示词会作为系统提示发给模型。可以建多条，点一条即切换。", "The prompt is sent as the system message. Keep as many as you like; tap one to switch."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            items.forEach { p ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        SwitcherRow(
                            title = p.name,
                            subtitle = p.text.replace('\n', ' '),
                            selected = p.id == active,
                            onClick = { PromptStore.setActive(context, p.id); onChanged() }
                        )
                    }
                    IconButton(onClick = { onEdit(p) }) { Icon(Icons.Filled.Edit, contentDescription = tr("编辑提示词", "Edit prompt")) }
                    if (items.size > 1) IconButton(onClick = { PromptStore.delete(context, p.id); onChanged() }) {
                        Icon(Icons.Filled.Delete, contentDescription = tr("删除", "Delete"))
                    }
                }
            }
            OutlinedButton(
                onClick = { onEdit(PromptPreset(PromptStore.newId(), "", "")) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("新建提示词", "New prompt"))
            }
        }
    }
}

@Composable
private fun PromptEditDialog(initial: PromptPreset, onDismiss: () -> Unit, onSave: (PromptPreset) -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var text by remember { mutableStateOf(initial.text) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("编辑提示词", "Edit prompt")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text(tr("名称", "Name")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text(tr("提示词内容", "Prompt text")) }, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(initial.copy(name = name.trim().ifBlank { tr("未命名", "Untitled") }, text = text.trim())) }, enabled = text.isNotBlank()) { Text(tr("保存", "Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } }
    )
}


/**
 * 顶部渐隐：用遮罩把内容的上边缘淡出到透明（Agora 的做法是白色渐变，这里改成遮罩，
 * 这样不论背景是纯色、渐变还是自定义图片，都不会出现一块“贴纸”）。
 */
/** 按压回弹：手指按下时轻微缩小，松开用弹簧弹回；不消费事件，不影响原有点击。 */
internal fun Modifier.pressScale(minScale: Float = 0.96f): Modifier = composed {
    var pressed by remember { mutableStateOf(false) }
    val scale by androidx.compose.animation.core.animateFloatAsState(
        if (pressed) minScale else 1f,
        androidx.compose.animation.core.spring(dampingRatio = 0.55f, stiffness = 500f), label = "pressScale"
    )
    this
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    pressed = e.changes.any { it.pressed }
                }
            }
        }
        .graphicsLayer { scaleX = scale; scaleY = scale }
}

/** 列表项首次出现：从下方 14dp 淡入上滑。 */
internal fun Modifier.enterRise(): Modifier = composed {
    val p = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { p.animateTo(1f, androidx.compose.animation.core.tween(320, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
    this.graphicsLayer { alpha = p.value; translationY = (1f - p.value) * 14.dp.toPx() }
}

internal fun Modifier.fadeTopEdge(height: androidx.compose.ui.unit.Dp): Modifier =
    this.graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val h = height.toPx()
            drawRect(
                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color.Black),
                    startY = 0f,
                    endY = h
                ),
                size = androidx.compose.ui.geometry.Size(size.width, h),
                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn
            )
        }


/**
 * 内容向上滚动时，视口顶部边缘淡出（白色渐变效果）。
 * 渐变高度随滚动距离从 0 渐变到 maxHeight，所以在顶部静止时不会遮住第一张卡片；
 * 视口顶部紧贴标题栏，标题折叠变小后视口上移，渐变会自动跟着走。
 */
internal fun Modifier.fadeTopEdgeWhenScrolled(scrollPx: () -> Int, maxHeight: androidx.compose.ui.unit.Dp): Modifier =
    this.graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val h = minOf(scrollPx().toFloat(), maxHeight.toPx())
            if (h > 1f) drawRect(
                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color.Black), startY = 0f, endY = h
                ),
                size = androidx.compose.ui.geometry.Size(size.width, h),
                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn
            )
        }


/** 历史对话（参考 PocketPal 的会话列表）：搜索、按日期分组、置顶、重命名、复制、删除、多选删除。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ChatHistorySheet(onDismiss: () -> Unit, onOpen: (String) -> Unit, onNew: () -> Unit) {
    val context = LocalContext.current
    var items by remember { mutableStateOf<List<SavedChat>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selecting by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<SavedChat?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun reload() { scope.launch { items = withContext(kotlinx.coroutines.Dispatchers.IO) { ChatStore.list(context) } } }
    LaunchedEffect(Unit) { items = withContext(kotlinx.coroutines.Dispatchers.IO) { ChatStore.list(context) }; loaded = true }

    renaming?.let { r ->
        var text by remember(r.id) { mutableStateOf(r.title) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(tr("重命名对话", "Rename chat")) },
            text = { androidx.compose.material3.OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text(tr("留空则恢复自动标题", "Leave empty for the automatic title")) }) },
            confirmButton = { TextButton(onClick = { ChatStore.rename(context, r.id, text); renaming = null; reload() }) { Text(tr("确定", "OK")) } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(tr("取消", "Cancel")) } }
        )
    }

    val now = System.currentTimeMillis()
    fun groupOf(c: SavedChat): String {
        if (c.pinned) return tr("置顶", "Pinned")
        val days = ((now - c.updatedAt) / 86_400_000L).toInt()
        val cal = java.util.Calendar.getInstance()
        val todayStart = cal.apply { set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
        return when {
            c.updatedAt >= todayStart -> tr("今天", "Today")
            c.updatedAt >= todayStart - 86_400_000L -> tr("昨天", "Yesterday")
            days <= 7 -> tr("最近 7 天", "Last 7 days")
            days <= 30 -> tr("最近 30 天", "Last 30 days")
            else -> tr("更早", "Older")
        }
    }
    val shown = remember(items, query) {
        val q = query.trim()
        items.filter { q.isEmpty() || it.title.contains(q, ignoreCase = true) }
            .sortedWith(compareByDescending<SavedChat> { it.pinned }.thenByDescending { it.updatedAt })
    }
    val grouped = shown.groupBy { groupOf(it) }

    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (selecting) tr("已选 ", "Selected ") + selected.size else tr("历史对话", "Chat history"),
                    style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f)
                )
                if (selecting) {
                    TextButton(onClick = { selected = if (selected.size == shown.size) emptySet() else shown.map { it.id }.toSet() }) { Text(tr("全选", "All")) }
                    TextButton(
                        enabled = selected.isNotEmpty(),
                        onClick = {
                            selected.forEach { id ->
                                ChatStore.delete(context, id)
                                if (id == ChatSession.currentId) ChatSession.currentId = ChatStore.newId()
                            }
                            selected = emptySet(); selecting = false; reload()
                        }
                    ) { Text(tr("删除", "Delete"), color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { selecting = false; selected = emptySet() }) { Text(tr("取消", "Cancel")) }
                } else {
                    if (items.isNotEmpty()) TextButton(onClick = { selecting = true }) { Text(tr("选择", "Select")) }
                    androidx.compose.material3.FilledTonalButton(onClick = onNew, enabled = !ChatSession.state.isGenerating) {
                        Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(tr("新对话", "New chat"))
                    }
                }
            }
            if (items.size > 5) {
                Spacer(Modifier.height(8.dp))
                androidx.compose.material3.OutlinedTextField(
                    query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    placeholder = { Text(tr("搜索历史对话", "Search chats")) },
                    shape = RoundedCornerShape(50)
                )
            }
            Spacer(Modifier.height(8.dp))
            if (loaded && items.isEmpty()) {
                Text(tr("还没有历史对话。聊过之后会自动保存在这里。", "No saved chats yet. Chats are saved here automatically."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 24.dp))
            } else if (loaded && shown.isEmpty()) {
                Text(tr("没有匹配的对话", "No matching chats"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 24.dp))
            }
            LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                grouped.forEach { (g, list) ->
                    item(key = "g_$g") {
                        Text(g, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp))
                    }
                    items(list, key = { it.id }) { c ->
                        val cur = c.id == ChatSession.currentId
                        val checked = c.id in selected
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = when { checked -> MaterialTheme.colorScheme.tertiaryContainer; cur -> MaterialTheme.colorScheme.secondaryContainer; else -> MaterialTheme.colorScheme.surfaceContainerHigh },
                            modifier = Modifier.fillMaxWidth().combinedClickable(
                                onClick = { if (selecting) selected = if (checked) selected - c.id else selected + c.id else onOpen(c.id) },
                                onLongClick = { if (!selecting) { selecting = true; selected = setOf(c.id) } }
                            )
                        ) {
                            Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (selecting) {
                                    androidx.compose.material3.Checkbox(checked, { selected = if (checked) selected - c.id else selected + c.id })
                                } else if (c.pinned) {
                                    Icon(Icons.Filled.PushPin, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(8.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(c.title.ifBlank { tr("（图片对话）", "(image chat)") }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(c.updatedAt)) + " · " + c.count + tr(" 条", " msgs"),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (!selecting) Box {
                                    IconButton(onClick = { menuFor = c.id }) { Icon(Icons.Filled.MoreVert, tr("更多", "More"), Modifier.size(20.dp)) }
                                    androidx.compose.material3.DropdownMenu(expanded = menuFor == c.id, onDismissRequest = { menuFor = null }) {
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text(if (c.pinned) tr("取消置顶", "Unpin") else tr("置顶", "Pin")) },
                                            onClick = { menuFor = null; ChatStore.setPinned(context, c.id, !c.pinned); reload() }
                                        )
                                        androidx.compose.material3.DropdownMenuItem(text = { Text(tr("重命名", "Rename")) }, onClick = { menuFor = null; renaming = c })
                                        androidx.compose.material3.DropdownMenuItem(text = { Text(tr("复制对话", "Duplicate")) }, onClick = { menuFor = null; ChatStore.duplicate(context, c.id); reload() })
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text(tr("删除", "Delete"), color = MaterialTheme.colorScheme.error) },
                                            onClick = {
                                                menuFor = null
                                                ChatStore.delete(context, c.id)
                                                if (cur) ChatSession.currentId = ChatStore.newId()
                                                reload()
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
