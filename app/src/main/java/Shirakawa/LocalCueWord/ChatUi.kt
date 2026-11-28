@file:OptIn(ExperimentalLayoutApi::class)

package Shirakawa.LocalCueWord

import Shirakawa.LocalCueWord.llm.*
import Shirakawa.LocalCueWord.llm.DownloadProgress
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.vector.ImageVector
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
private fun tr(zh: String, en: String): String =
    if (java.util.Locale.getDefault().language.startsWith("zh")) zh else en

val ChatTabIcon: ImageVector get() = Icons.Filled.Chat
fun chatTabLabel(): String = tr("对话", "Chat")

// ───────────────────────── 设置项 ─────────────────────────

/** 对话后端、下载源、推理设备的偏好。 */
object LlmPrefs {
    private fun sp(c: Context) = c.getSharedPreferences("llm_prefs", Context.MODE_PRIVATE)
    fun baseUrl(c: Context): String = sp(c).getString("base_url", "") ?: ""
    fun apiKey(c: Context): String = sp(c).getString("api_key", "") ?: ""
    fun model(c: Context): String = sp(c).getString("model", "") ?: ""

    /** auto / cpu / gpu / npu */
    fun device(c: Context): String = sp(c).getString("device", "auto") ?: "auto"
    fun source(c: Context): HfSource = HfSource.fromId(sp(c).getString("hf_source", HfSource.HF_MIRROR.id))

    fun putString(c: Context, key: String, value: String) = sp(c).edit().putString(key, value).apply()

    fun backendName(c: Context): String {
        val m = model(c).trim()
        if (m.isNotEmpty()) return m
        return HfApi.hostOf(baseUrl(c)).ifEmpty { baseUrl(c) }
    }
}

// ───────────────────────── 全局会话（切换标签页不丢） ─────────────────────────

object ChatSession {
    var state by mutableStateOf(ChatState())

    /** 模型页当前显示哪一块：0 = 反推模型，1 = GGUF 对话模型。 */
    var modelSection by mutableStateOf(0)

    private var controller: ChatController? = null
    private var hubController: GgufHub? = null

    @Synchronized
    fun hub(context: Context): GgufHub =
        hubController ?: GgufHub(context.applicationContext).also { hubController = it }

    @Synchronized
    fun chat(context: Context): ChatController {
        controller?.let { return it }
        val app = context.applicationContext
        val engine = OpenAiCompatEngine({ LlmPrefs.baseUrl(app) }, { LlmPrefs.apiKey(app) }, { LlmPrefs.model(app) })
        val hub = hub(app)
        val source = { LlmPrefs.source(app) }
        val tools = listOf(
            SearchModelsTool(hub.client, source),
            ListModelFilesTool(hub.client, source),
            ListLocalModelsTool(hub.library)
        )
        val c = ChatController(
            engineProvider = { engine },
            agentTools = tools,
            onChange = { state = it }
        )
        controller = c
        if (LlmPrefs.baseUrl(app).isNotBlank()) c.markReady(LlmPrefs.backendName(app))
        return c
    }
}

// ───────────────────────── 模型库控制器 ─────────────────────────

class GgufHub(private val app: Context) {
    val library = GgufLibrary(File(app.getExternalFilesDir(null) ?: app.filesDir, "gguf_models"))
    val client = HfClient()
    private val downloader = GgufDownloader()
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
            downloading = false
            progress = null
            local = library.list()
        }
    }

    fun cancelDownload() = cancelFlag.set(true)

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
    IconButton(onClick = onClick, modifier = Modifier.clip(RoundedCornerShape(14.dp))) {
        Icon(Icons.Filled.Settings, contentDescription = tr("设置", "Settings"))
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

// ───────────────────────── 对话页 ─────────────────────────

@Composable
fun ChatTabScreen(modifier: Modifier = Modifier, onOpenModels: () -> Unit) {
    val context = LocalContext.current
    val controller = remember { ChatSession.chat(context) }
    val state = ChatSession.state
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val lastLength = state.messages.lastOrNull()?.content?.length ?: 0

    LaunchedEffect(state.messages.size, lastLength) {
        if (state.messages.isNotEmpty()) listState.scrollToItem(state.messages.size - 1)
    }

    Column(modifier = modifier.fillMaxSize().imePadding()) {
        // 顶部：当前后端 + 清空
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).clickable { onOpenModels() }
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(
                        text = if (state.loadedModelName != null) "OpenAI-compatible · ${state.loadedModelName}" else tr("未连接模型", "No model connected"),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = tr("点这里去【模型】页配置 / 下载", "Tap to configure / download in Models"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(onClick = { controller.clear() }, enabled = !state.isGenerating && state.messages.isNotEmpty()) {
                Icon(Icons.Filled.DeleteSweep, contentDescription = tr("清空对话", "Clear chat"))
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.messages.isEmpty()) {
                ChatEmptyState(onPick = { input = it })
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(state.messages, key = { it.id }) { msg -> ChatBubble(msg, generating = state.isGenerating) }
                }
            }
        }

        if (state.loadedModelName == null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr("还没有配置对话后端。填入 API 地址（局域网的 llama-server / Ollama 等）后就能聊天。", "No chat backend yet. Enter an OpenAI-compatible API address to start."),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onOpenModels) { Text(tr("去配置", "Set up")) }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text(tr("问我：搜 qwen 的 GGUF 模型…", "Ask: find qwen GGUF models…")) },
                maxLines = 4,
                shape = RoundedCornerShape(24.dp)
            )
            if (state.isGenerating) {
                FilledTonalButton(onClick = { controller.stop() }, shape = RoundedCornerShape(20.dp)) {
                    Icon(Icons.Filled.Stop, contentDescription = tr("停止", "Stop"))
                }
            } else {
                Button(
                    onClick = { if (controller.send(input)) input = "" },
                    enabled = input.isNotBlank() && !state.isLoadingModel,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(Icons.Filled.Send, contentDescription = tr("发送", "Send"))
                }
            }
        }
    }
}

@Composable
private fun ChatEmptyState(onPick: (String) -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("💬", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(8.dp))
        Text(tr("和助手聊聊，或者让它帮你找模型", "Chat, or let the assistant find models for you"), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            tr("它会按标签搜索 Hugging Face 的 GGUF 模型，并看你本地已有哪些", "It searches GGUF models on Hugging Face by tag and checks what you already have"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(
                tr("搜索带 qwen3 标签的 GGUF 小模型", "Find small GGUF models tagged qwen3"),
                tr("有哪些 text-generation 模型下载量最高？", "Most downloaded text-generation GGUF models?"),
                tr("我本地已经有哪些模型？", "Which models do I have locally?")
            ).forEach { s ->
                AssistChip(onClick = { onPick(s) }, label = { Text(s, maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
        }
    }
}

@Composable
private fun ChatBubble(msg: ChatMessage, generating: Boolean) {
    val scheme = MaterialTheme.colorScheme
    when {
        msg.role == ChatRole.USER -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(
                color = scheme.primary,
                shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
                modifier = Modifier.widthIn(max = 300.dp)
            ) {
                SelectionContainer {
                    Text(msg.content, color = scheme.onPrimary, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                }
            }
        }

        msg.kind == ChatKind.THOUGHT -> BubbleCard(scheme.surfaceVariant.copy(alpha = 0.5f)) {
            Text("Thought", style = MaterialTheme.typography.labelSmall, color = scheme.primary, fontWeight = FontWeight.Bold)
            Text(
                msg.content.ifBlank { "…" },
                style = MaterialTheme.typography.bodySmall,
                fontStyle = FontStyle.Italic,
                color = scheme.onSurfaceVariant
            )
        }

        msg.kind == ChatKind.ACTION -> BubbleCard(scheme.secondaryContainer) {
            Text("Action", style = MaterialTheme.typography.labelSmall, color = scheme.onSecondaryContainer, fontWeight = FontWeight.Bold)
            Text(msg.title, fontWeight = FontWeight.Bold, color = scheme.onSecondaryContainer)
            Text("Action Input", style = MaterialTheme.typography.labelSmall, color = scheme.onSecondaryContainer)
            Text(
                msg.content,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = scheme.onSecondaryContainer
            )
        }

        msg.kind == ChatKind.OBSERVATION -> {
            var expanded by remember(msg.id) { mutableStateOf(false) }
            BubbleCard(
                if (msg.isError) scheme.errorContainer else scheme.tertiaryContainer,
                modifier = Modifier.clickable { expanded = !expanded }
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(
                        tr("工具结果", "Tool result") + " · " + msg.title,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    msg.content,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = if (expanded) Int.MAX_VALUE else 5,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        else -> {
            val isFinal = msg.kind == ChatKind.FINAL
            BubbleCard(if (msg.isError) scheme.errorContainer else scheme.surfaceVariant) {
                if (isFinal && !msg.isError) {
                    Text("Final Answer", style = MaterialTheme.typography.labelSmall, color = scheme.primary, fontWeight = FontWeight.Bold)
                }
                SelectionContainer {
                    Text(
                        text = if (msg.content.isEmpty() && generating) "…" else msg.content,
                        color = if (msg.isError) scheme.onErrorContainer else scheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun BubbleCard(
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(color = color, shape = RoundedCornerShape(16.dp), modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            content()
        }
    }
}

// ───────────────────────── 模型页：切换条 ─────────────────────────

@Composable
fun ModelSectionSwitch() {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        FilterChip(
            selected = ChatSession.modelSection == 0,
            onClick = { ChatSession.modelSection = 0 },
            label = { Text(tr("反推模型", "Tagger models")) }
        )
        FilterChip(
            selected = ChatSession.modelSection == 1,
            onClick = { ChatSession.modelSection = 1 },
            label = { Text(tr("GGUF 对话模型", "GGUF chat models")) }
        )
    }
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

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (hub.downloading || hub.downloadMessage != null) DownloadStatusCard(hub)
        BackendCard()
        DeviceCard()
        if (hub.selectedRepo != null) RepoDetailCard(hub) else SearchCard(hub)
        LocalModelsCard(hub)
    }
}

@Composable
private fun DownloadStatusCard(hub: GgufHub) {
    SectionCard(if (hub.downloading) tr("正在下载", "Downloading") else tr("下载结果", "Download result")) {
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
            OutlinedButton(onClick = { hub.cancelDownload() }) { Text(tr("暂停", "Pause")) }
        } else {
            Text(hub.downloadMessage.orEmpty(), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun BackendCard() {
    val context = LocalContext.current
    val controller = remember { ChatSession.chat(context) }
    var url by remember { mutableStateOf(LlmPrefs.baseUrl(context)) }
    var key by remember { mutableStateOf(LlmPrefs.apiKey(context)) }
    var model by remember { mutableStateOf(LlmPrefs.model(context)) }
    var saved by remember { mutableStateOf<String?>(null) }

    SectionCard(tr("对话后端（API）", "Chat backend (API)")) {
        Text(
            tr(
                "填任意 OpenAI 兼容接口：电脑或另一台手机上的 llama-server、Ollama、LM Studio，或云端 API。",
                "Any OpenAI-compatible endpoint: llama-server, Ollama, LM Studio, or a cloud API."
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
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
        Button(onClick = {
            LlmPrefs.putString(context, "base_url", url.trim())
            LlmPrefs.putString(context, "model", model.trim())
            LlmPrefs.putString(context, "api_key", key.trim())
            if (url.isNotBlank()) {
                controller.markReady(LlmPrefs.backendName(context))
                saved = tr("✅ 已保存，去【对话】页试试", "✅ Saved. Try it in Chat")
            } else {
                controller.unloadModel()
                saved = tr("已清除后端配置", "Backend cleared")
            }
        }) { Text(tr("保存", "Save")) }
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
private fun DeviceCard() {
    val context = LocalContext.current
    var device by remember { mutableStateOf(LlmPrefs.device(context)) }
    SectionCard(tr("推理设备（本地模型）", "Inference device (local)")) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("auto" to tr("自动", "Auto"), "cpu" to "CPU", "gpu" to "GPU", "npu" to "NPU").forEach { (id, label) ->
                FilterChip(
                    selected = device == id,
                    onClick = { device = id; LlmPrefs.putString(context, "device", id) },
                    label = { Text(label) }
                )
            }
        }
        Text(
            tr(
                "偏好会保存下来，等本机推理引擎接入后用于选择 CPU / GPU / NPU。目前这个版本还没有内置本机推理引擎，对话走上面的 API 后端；下载的 GGUF 文件先存好。",
                "The preference is saved for when an on-device engine is integrated. This build has no built-in engine yet, so chat uses the API backend above; downloaded GGUF files are stored for later."
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SearchCard(hub: GgufHub) {
    SectionCard(tr("下载 GGUF 模型", "Download GGUF models")) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HfSource.values().forEach { s ->
                FilterChip(
                    selected = hub.source == s,
                    onClick = { hub.changeSource(s) },
                    label = { Text(if (s == HfSource.HF_MIRROR) tr("hf-mirror 镜像", "hf-mirror") else "Hugging Face") }
                )
            }
        }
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
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                HfSort.DOWNLOADS to tr("下载量", "Downloads"),
                HfSort.LIKES to tr("点赞", "Likes"),
                HfSort.RECENT to tr("最新", "Recent")
            ).forEach { (s, label) ->
                FilterChip(selected = hub.sort == s, onClick = { hub.sort = s }, label = { Text(label) })
            }
        }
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
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { hub.openRepo(m) }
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
                        GgufDownloader.formatBytes(v.totalBytes) + if (v.isSharded) tr("（${v.files.size} 个分片）", " (${v.files.size} shards)") else "",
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
    SectionCard(tr("已下载 / 已导入", "Downloaded / imported")) {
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
        FilledTonalButton(onClick = onChat, shape = RoundedCornerShape(18.dp), modifier = Modifier.weight(1f)) {
            Icon(Icons.Filled.Chat, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(tr("对话", "Chat"))
        }
        FilledTonalButton(onClick = onModels, shape = RoundedCornerShape(18.dp), modifier = Modifier.weight(1f)) {
            Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(tr("下载 GGUF", "Get GGUF"))
        }
    }
}
