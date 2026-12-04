package Shirakawa.LocalCueWord

import Shirakawa.LocalCueWord.lan.LanApiPrefs
import Shirakawa.LocalCueWord.llm.AgentTool
import Shirakawa.LocalCueWord.ml.TaggerEngine
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 对话里的“反推图片”工具：直接用 app 里已选好的反推模型给用户选的图片打 tag。
 * 引擎在对话里单独持有，空闲 3 分钟后释放，不和局域网 API 服务抢资源（各自一份）。
 */
/** 列出可用的反推（打 tag）模型和当前选中的那个。 */
class ListTaggerModelsTool(private val app: Context) : AgentTool {
    override val name = "list_tagger_models"
    override val description = "列出手机上可用的反推模型（如 pix、wd1.4）。无参数，写 {}"
    override fun run(args: Map<String, Any?>): String {
        val selected = LanApiPrefs.prefs(app).getString("selected_ai_model_id", TaggerEngine.DEFAULT_MODEL_ID)
        val all = TaggerEngine.scanModelConfigs(app)
        if (all.isEmpty()) return "还没有可用的反推模型。"
        return all.joinToString("\n") { (if (it.id == selected) "* " else "- ") + it.id } + "\n（* 为当前选中）"
    }
}

/** 读取“记录”页里的识别历史，让 AI 能回答“我之前识别过什么”。 */
class HistoryTool(private val app: Context) : AgentTool {
    override val name = "get_history"
    override val description = "读取识别历史。参数 {\"limit\": 5, \"query\": \"关键词\"}，都可省略"
    override fun run(args: Map<String, Any?>): String {
        val limit = ((args["limit"] as? Number)?.toInt() ?: 5).coerceIn(1, 20)
        val q = (args["query"] as? String)?.trim().orEmpty()
        val all = loadTagRecords(app, "history_tag_records")
        val hit = (if (q.isEmpty()) all else all.filter { it.text.contains(q, true) }).take(limit)
        if (hit.isEmpty()) return "没有找到识别历史。"
        return hit.joinToString("\n\n") { "#${it.id}\n${it.text.take(600)}" }
    }
}

class TagImageTool(
    private val app: Context,
    private val image: () -> Uri?
) : AgentTool {
    override val name = "tag_image"
    override val description = "对用户发来的图片做反推得到 tag。参数 {\"model\": \"模型名或 id（可用 list_tagger_models 查看）\", \"threshold\": 0.35}，都可省略；阈值 0.05~0.95，越小 tag 越多"

    override fun run(args: Map<String, Any?>): String {
        val uri = image() ?: return "还没有选择图片。请点输入框左边的图片按钮选一张图，再说“反推”。"
        val bitmap = decode(uri) ?: throw IllegalStateException("无法读取这张图片")
        val threshold = (args["threshold"] as? Number)?.toFloat()?.coerceIn(0.05f, 0.95f) ?: DEFAULT_THRESHOLD
        val prefs = LanApiPrefs.prefs(app)
        val selectedId = prefs.getString(KEY_SELECTED_MODEL, TaggerEngine.DEFAULT_MODEL_ID) ?: TaggerEngine.DEFAULT_MODEL_ID
        // AI 可以按名字指定反推模型（不区分大小写、可只写一部分，如 "pix"、"wd1.4"）
        val wanted = (args["model"] as? String)?.trim().orEmpty()
        val modelId = if (wanted.isEmpty()) selectedId else {
            val all = TaggerEngine.scanModelConfigs(app)
            (all.firstOrNull { it.id.equals(wanted, true) } ?: all.firstOrNull { it.id.contains(wanted, true) })?.id
                ?: throw IllegalStateException("没有名为“$wanted”的反推模型。可用：" + all.joinToString("、") { it.id })
        }

        val tags = synchronized(Holder.lock) {
            try {
                val config = TaggerEngine.scanModelConfigs(app).firstOrNull { it.id == modelId }
                    ?: throw IllegalStateException("当前选择的反推模型不存在：$modelId，请到【模型】页重新选择")
                val eng = Holder.engine ?: TaggerEngine(app).also { Holder.engine = it }
                eng.highPerformanceMode = prefs.getString(KEY_PERF_MODE, DEFAULT_PERF_MODE) ?: DEFAULT_PERF_MODE
                if (Holder.loadedId != config.id) {
                    val err = eng.load(config)
                    if (err != null) throw IllegalStateException(err)
                    Holder.loadedId = config.id
                }
                eng.tag(bitmap, threshold)
            } finally {
                Holder.scheduleRelease()
            }
        }
        if (tags.isEmpty()) return "模型 $modelId 没有找到高于 $threshold 的 tag，可以把阈值调低再试。"
        val names = tags.sortedByDescending { it.score }.take(MAX_TAGS).joinToString(", ") { it.name }
        return "模型 $modelId，阈值 $threshold，共 ${tags.size} 个 tag：\n$names"
    }

    /** 读图并缩小到最长边 1536，避免大图撑爆内存。 */
    private fun decode(uri: Uri): Bitmap? = try {
        val resolver = app.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        var longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / 2 >= MAX_SIDE) { sample *= 2; longest /= 2 }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    } catch (e: Exception) {
        null
    }

    private object Holder {
        val lock = Any()
        var engine: TaggerEngine? = null
        var loadedId: String? = null
        private val handler = Handler(Looper.getMainLooper())
        private var lastUsed = 0L
        private val release = Runnable {
            synchronized(lock) {
                if (SystemClock.elapsedRealtime() - lastUsed >= IDLE_MS - 1000) {
                    runCatching { engine?.close() }
                    engine = null
                    loadedId = null
                }
            }
        }

        fun scheduleRelease() {
            lastUsed = SystemClock.elapsedRealtime()
            handler.removeCallbacks(release)
            handler.postDelayed(release, IDLE_MS)
        }
    }

    companion object {
        private const val DEFAULT_THRESHOLD = 0.35f
        private const val MAX_TAGS = 80
        private const val MAX_SIDE = 1536
        private const val IDLE_MS = 3 * 60 * 1000L
        private const val KEY_SELECTED_MODEL = "selected_ai_model_id"
        private const val KEY_PERF_MODE = "inference_performance_mode"
        private const val DEFAULT_PERF_MODE = "performance"
    }
}
