package Shirakawa.LocalCueWord.llm

import java.io.File

/** 原生库回调：每产出一段完整文字调用一次，返回 false 表示停止生成。 */
interface PieceCallback {
    fun onPiece(piece: String): Boolean
}

/**
 * llama.cpp 的 JNI 入口（见 app/src/main/cpp/llama_jni.cpp）。
 * 思路参考 PocketPal 用的 llama.rn：同样是 llama.cpp 的移动端封装，这里直接用 JNI，不依赖 React Native。
 * llama.cpp 为 MIT 许可，版权归 The ggml authors。
 */
object LlamaNative {
    @Volatile private var state = 0 // 0 未尝试 / 1 成功 / -1 失败
    @Volatile var loadError: String? = null
        private set

    /** 是否能用：arm64 需要 dotprod（/proc/cpuinfo 里的 asimddp），否则加载会因非法指令崩溃。 */
    @Synchronized
    fun ensureLoaded(): Boolean {
        if (state != 0) return state == 1
        state = try {
            val arch = System.getProperty("os.arch").orEmpty().lowercase()
            if ((arch.contains("aarch64") || arch.contains("arm64")) && !cpuHasDotProd()) {
                loadError = "这颗芯片不支持 ARMv8.2 dotprod 指令，无法运行本地模型"
                -1
            } else {
                System.loadLibrary("cuellama")
                nativeInit(libDir)
                1
            }
        } catch (e: Throwable) {
            loadError = "本地推理库未能加载：${e.message}"
            -1
        }
        return state == 1
    }

    private fun cpuHasDotProd(): Boolean = runCatching {
        File("/proc/cpuinfo").useLines { lines ->
            lines.any { it.startsWith("Features") && it.split(' ', '\t').contains("asimddp") }
        }
    }.getOrDefault(false)

    /** 应用的 nativeLibraryDir，由界面层在首次使用前设置；动态后端（NPU/OpenCL）和 DSP 内核库都放在这里。 */
    @Volatile var libDir: String = ""

    external fun nativeInit(libDir: String)
    external fun nativeDevices(): String
    external fun nativeLastError(): String
    external fun nativeSystemInfo(): String
    external fun nativeSupportsGpu(): Boolean
    external fun nativeLoad(path: String, nCtx: Int, nThreads: Int, device: String, vocabOnly: Boolean, gpuLayers: Int, loadMode: Int, repack: Int, kvQuant: Int, nBatch: Int, ramBudgetMb: Int): Long
    external fun nativeLoadInfo(handle: Long): String
    external fun nativeResetCache(handle: Long)
    external fun nativeTemplateInfo(handle: Long): String
    external fun nativeCountTokens(handle: Long, text: String): Int
    external fun nativeStats(handle: Long): String
    external fun nativeFree(handle: Long)
    external fun nativeApplyTemplate(handle: Long, roles: Array<String>, contents: Array<String>): String
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, temperature: Float, topP: Float, topK: Int, minP: Float, repeatPenalty: Float, callback: PieceCallback): Int

    data class NativeDevice(val name: String, val description: String, val type: Int)

    /** 本机引擎检测到的设备（CPU / Vulkan / OpenCL / Hexagon NPU 等）。 */
    fun devices(): List<NativeDevice> = if (!ensureLoaded()) emptyList() else runCatching {
        nativeDevices().lines().filter { it.isNotBlank() }.map {
            val p = it.split('\t')
            NativeDevice(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }, p.getOrElse(2) { "0" }.toIntOrNull() ?: 0)
        }
    }.getOrDefault(emptyList())

    /** 按用户的选择挑设备名前缀；返回 null 表示这台机器没有该类设备。 */
    fun pickDevice(pref: String): String? {
        val names = devices().map { it.name }
        return when (pref) {
            "npu" -> names.firstOrNull { it.startsWith("HTP") }?.let { "HTP" }
            "gpu" -> names.firstOrNull { it.contains("OpenCL", true) }?.let { "GPUOpenCL" }
                ?: names.firstOrNull { it.startsWith("Vulkan") }?.let { "Vulkan" }
            else -> null
        }
    }

    fun deviceSummary(): String = devices().joinToString(" · ") { it.name }.ifBlank { "CPU" }

    fun supportsGpu(): Boolean = ensureLoaded() && runCatching { nativeSupportsGpu() }.getOrDefault(false)
}

/**
 * 真正的本地推理引擎：llama.cpp（CPU，构建时探测到 Vulkan 则带 GPU）。
 * device：auto / cpu / gpu / npu。NPU（高通 Hexagon）需要 Hexagon SDK，这个构建没有，会回落到 GPU 或 CPU。
 */
/**
 * 本地推理的高级参数。gpuLayers<0 = 自动；loadMode：-1 默认 / 0 不映射 / 1 mmap / 2 mlock / 3 mmap+mlock；repack：-1 默认 / 0 关 / 1 开；
 * kvQuant：0 = F16 / 1 = Q8_0 / 2 = Q4_0（只在 CPU / Vulkan 后端生效）；batch：0 = 按内存自动。
 */
data class LlamaAdvanced(
    val gpuLayers: Int = -1,
    val loadMode: Int = -1,
    val repack: Int = -1,
    val topK: Int = 40,
    val minP: Float = 0f,
    val repeatPenalty: Float = 1.0f,
    val kvQuant: Int = 0,
    val batch: Int = 0
)

/** 推理性能快照。数值全部来自 llama.cpp 自己的计时（llama_perf_context）和系统内存统计，不做估造。 */
data class LlamaMetrics(
    val promptTokens: Int, val promptMs: Double,
    val genTokens: Int, val genMs: Double,
    val reusedTokens: Int, val promptTotal: Int,
    val kvTokens: Int, val nCtx: Int, val kvBytesEstimate: Long,
    val ramMb: Long, val trimmedMessages: Int
) {
    /** 提示词处理速度（只统计这一轮真正解码的 token，复用的不算）。没有数据返回 null。 */
    val ppSpeed: Double? get() = if (promptTokens > 0 && promptMs > 1.0) promptTokens * 1000.0 / promptMs else null
    val tgSpeed: Double? get() = if (genTokens > 0 && genMs > 1.0) genTokens * 1000.0 / genMs else null
}

class LlamaCppEngine(
    private val threads: () -> Int,
    private val device: () -> String,
    private val contextSize: () -> Int = { 4096 },
    private val adv: () -> LlamaAdvanced = { LlamaAdvanced() },
    /** 给“模型 + KV 缓存”的内存预算（MB），0 = 不限制。由界面层按设备当前可用内存算。 */
    private val memBudgetMb: () -> Int = { 0 },
    /** 当前设备总内存（GB），用来自动选 batch。 */
    private val totalRamGb: () -> Double = { 8.0 }
) : LlmEngine {
    override val name: String = "llama.cpp"
    override val isAvailable: Boolean get() = LlamaNative.ensureLoaded()

    private val lock = Any()
    @Volatile private var handle = 0L
    @Volatile private var stopRequested = false
    @Volatile private var busy = false
    /** 最近加载的模型文件：闲置卸载后，下次发送时按它自动重新加载。显式 unload() 会清掉它。 */
    @Volatile private var lastModelFile: File? = null
    @Volatile private var lastUsedAt = System.currentTimeMillis()
    @Volatile var ctxActual: Int = 0
        private set
    /** 加载时的实际取值与自动调整说明，如 "ctx=4096 batch=512/512 kv=F16 …"。 */
    @Volatile var loadInfo: String = ""
        private set
    @Volatile var templateInfo: String = ""
        private set
    @Volatile private var lastTrimmed = 0
    @Volatile private var lastRun: LlamaMetrics? = null
    @Volatile var idleUnloaded = false
        private set

    /** 最近一次实际使用的设备说明，给界面显示。 */
    @Volatile var lastDeviceNote: String = ""
        private set

    override fun load(modelFile: File): Result<Unit> {
        if (!LlamaNative.ensureLoaded()) return Result.failure(IllegalStateException(LlamaNative.loadError ?: "本地推理库不可用"))
        unload()
        synchronized(lock) {
            val pref = device()
            var npuSkipped = false
            // auto：能用 GPU 就用 GPU，否则 CPU；NPU 只在用户明确选择时启用（后端还在实验阶段）
            val chosen = when (pref) {
                "cpu" -> null
                // Hexagon 后端目前只能算 Q4_0 / Q8_0 / MXFP4，其他量化（如 Q4_K_M）会卡住不出字：自动改用 GPU/CPU
                "npu" -> if (Regex("(?i)(q4_0|q8_0|mxfp4)").containsMatchIn(modelFile.name)) LlamaNative.pickDevice("npu")
                         else { npuSkipped = true; null } // 不是 Q4_0/Q8_0：NPU 跑不了，下面按 OpenCL → CPU 顺序降级
                // OpenCL(Adreno) 只实现了 Q4_0 / Q8_0，别的量化放上去会卡死：
                //   auto = 只有 Q4_0/Q8_0 才用 GPU，其余用最稳的 CPU；手动选 GPU 时，非 Q4_0/Q8_0 改用 Vulkan（支持 K-quant）
                else -> {
                    val oclOk = Regex("(?i)(q4_0|q8_0)").containsMatchIn(modelFile.name)
                    val dev = LlamaNative.devices().map { it.name }
                    when {
                        pref == "auto" && !oclOk -> null
                        oclOk -> LlamaNative.pickDevice("gpu")
                        dev.any { it.startsWith("Vulkan") } -> "Vulkan"
                        else -> null
                    }
                }
            }
            var note = when {
                npuSkipped -> "CPU（NPU 只支持 Q4_0 / Q8_0；这个模型的量化 OpenCL 也不支持，已用 CPU）"
                chosen == null && pref == "auto" -> "CPU（自动模式：非 Q4_0/Q8_0 量化用 CPU 最稳定）"
                chosen == null && (pref == "npu" || pref == "gpu") -> "CPU（这台设备没有可用的${if (pref == "npu") "NPU" else "GPU"}后端）"
                chosen == null -> "CPU"
                chosen == "HTP" -> "NPU (Hexagon)"
                chosen == "GPUOpenCL" -> "GPU (OpenCL)"
                else -> "GPU (Vulkan)"
            }
            // KV 量化只有 CPU 和 Vulkan 后端兼容（OpenCL / Hexagon 没有量化 KV 的 Flash Attention 内核），其余强制 F16，不硬开
            fun kvFor(dev: String?): Int = if (dev == null || dev == "Vulkan") adv().kvQuant else 0
            val gb = totalRamGb()
            val batch = if (adv().batch > 0) adv().batch else if (gb >= 10) 1024 else if (gb >= 6) 512 else 256
            fun doLoad(dev: String?) = LlamaNative.nativeLoad(
                modelFile.absolutePath, contextSize(), threads(), dev ?: "", false,
                adv().gpuLayers, adv().loadMode, adv().repack, kvFor(dev), batch, memBudgetMb()
            )
            var usedDev = chosen
            var h = doLoad(chosen)
            if (h == 0L && chosen != null) { // 加速设备加载失败（驱动、量化格式不支持很常见）：自动退回 CPU 再试一次
                val why = LlamaNative.nativeLastError()
                usedDev = null
                h = doLoad(null)
                note = "CPU（${note.substringBefore(' ')} 加载失败，已自动回落${if (why.isNotBlank()) "：$why" else ""}）"
            }
            if (h == 0L) {
                val err = LlamaNative.nativeLastError()
                val arch = Regex("unknown model architecture: '([^']+)'").find(err)?.groupValues?.get(1)
                val msg = if (arch != null)
                    "当前内置的 llama.cpp 还不支持「$arch」架构（语音/多模态等非文本对话模型常见）。请换成 Qwen3 / Llama / Gemma / Phi 等文本对话 GGUF。"
                else err.ifBlank { "模型加载失败" }
                return Result.failure(IllegalStateException(msg))
            }
            lastDeviceNote = note
            handle = h
            val info = LlamaNative.nativeLoadInfo(h)
            loadInfo = info.substringBefore('|')
            ctxActual = Regex("ctx=(\\d+)").find(info)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val adjust = info.substringAfter('|', "")
            if (adjust.isNotBlank()) lastDeviceNote = "$lastDeviceNote · $adjust"
            if (adv().kvQuant != 0 && usedDev != null && usedDev != "Vulkan") lastDeviceNote += " · KV 量化只支持 CPU / Vulkan，已用 F16"
            lastModelFile = modelFile
            lastUsedAt = System.currentTimeMillis()
            idleUnloaded = false
            templateInfo = ""
            lastRun = null
        }
        return Result.success(Unit)
    }

    /** 闲置卸载后，发送消息时自动把模型装回来。 */
    private fun ensureResident(): Result<Unit> {
        if (handle != 0L) return Result.success(Unit)
        val f = lastModelFile ?: return Result.failure(IllegalStateException("模型尚未加载"))
        if (!f.isFile) return Result.failure(IllegalStateException("模型文件不见了：${f.name}"))
        val keep = f
        val r = load(keep)
        if (r.isSuccess) lastModelFile = keep
        return r
    }

    /** 闲置超过 minutes 分钟就释放模型内存（0 = 不自动卸载）。返回是否真的卸载了。 */
    fun unloadIfIdle(minutes: Int): Boolean {
        if (minutes <= 0 || handle == 0L || busy) return false
        if (System.currentTimeMillis() - lastUsedAt < minutes * 60_000L) return false
        return releaseKeepingFile()
    }

    /** 系统内存紧张时调用：没在生成就释放模型，保留文件路径，下次发送自动重新加载。 */
    fun releaseKeepingFile(): Boolean {
        if (busy) return false
        synchronized(lock) {
            val h = handle
            if (h == 0L) return false
            val keep = lastModelFile
            handle = 0L
            LlamaNative.nativeFree(h)
            lastModelFile = keep
            idleUnloaded = true
            return true
        }
    }

    /** 当前性能快照（没加载模型时返回最近一次生成的结果）。可在任意线程轮询。 */
    fun metrics(): LlamaMetrics? {
        val h = handle
        if (h == 0L) return lastRun
        val p = runCatching { LlamaNative.nativeStats(h).split(',') }.getOrNull() ?: return lastRun
        if (p.size < 9) return lastRun
        val ram = runCatching { android.os.Debug.getPss() / 1024 }.getOrDefault(0L)
        return LlamaMetrics(
            promptTokens = p[0].toIntOrNull() ?: 0, promptMs = p[1].toDoubleOrNull() ?: 0.0,
            genTokens = p[2].toIntOrNull() ?: 0, genMs = p[3].toDoubleOrNull() ?: 0.0,
            reusedTokens = p[4].toIntOrNull() ?: 0, promptTotal = p[5].toIntOrNull() ?: 0,
            kvTokens = p[6].toIntOrNull() ?: 0, nCtx = p[7].toIntOrNull() ?: 0,
            kvBytesEstimate = p[8].toDoubleOrNull()?.toLong() ?: 0L, ramMb = ram, trimmedMessages = lastTrimmed
        )
    }

    override fun runSummary(): String? {
        val m = lastRun ?: return null
        val pp = m.ppSpeed?.let { "提示 %.1f t/s".format(java.util.Locale.US, it) }
        val tg = m.tgSpeed?.let { "生成 %.1f t/s".format(java.util.Locale.US, it) }
        val reuse = if (m.reusedTokens > 0) "复用 ${m.reusedTokens} tok" else null
        return listOfNotNull(pp, tg, reuse).joinToString(" · ").ifBlank { null }
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<Unit> {
        stopRequested = false
        busy = true
        try {
            ensureResident().onFailure { return Result.failure(it) }
            synchronized(lock) {
                val h = handle
                if (h == 0L) return Result.failure(IllegalStateException("模型尚未加载"))
                fun render(list: List<ChatMessage>): String {
                    val roles = list.map { if (it.role == ChatRole.SYSTEM) "system" else if (it.role == ChatRole.USER) "user" else "assistant" }.toTypedArray()
                    return LlamaNative.nativeApplyTemplate(h, roles, list.map { it.content }.toTypedArray())
                }
                // 按 token 数管理上下文：留出生成空间，超出就从最旧的非系统消息开始丢，而不是按条数硬砍
                val nCtx = ctxActual.takeIf { it > 0 } ?: contextSize()
                val reserve = params.maxTokens.coerceIn(128, (nCtx / 2).coerceAtLeast(128))
                var msgs = messages
                var prompt = render(msgs)
                if (prompt.isEmpty()) return Result.failure(IllegalStateException(LlamaNative.nativeLastError().ifBlank { "聊天模板失败" }))
                var tokens = LlamaNative.nativeCountTokens(h, prompt)
                var dropped = 0
                while (tokens >= 0 && tokens + reserve > nCtx) {
                    val idx = msgs.indexOfFirst { it.role != ChatRole.SYSTEM }
                    if (idx < 0 || msgs.size - idx <= 1) break // 只剩最后一条了，不能再丢
                    val next = msgs.toMutableList().also { it.removeAt(idx) }
                    // 丢掉之后开头如果是助手消息，一并丢掉：很多模板要求用户/助手交替，开头不能是助手
                    while (true) {
                        val i = next.indexOfFirst { it.role != ChatRole.SYSTEM }
                        if (i >= 0 && next.size - i > 1 && next[i].role == ChatRole.ASSISTANT) next.removeAt(i) else break
                    }
                    dropped += msgs.size - next.size
                    msgs = next
                    prompt = render(msgs)
                    tokens = LlamaNative.nativeCountTokens(h, prompt)
                }
                lastTrimmed = dropped
                templateInfo = LlamaNative.nativeTemplateInfo(h)
                val tail = StringBuilder()
                val cb = object : PieceCallback {
                    override fun onPiece(piece: String): Boolean {
                        if (stopRequested || isCancelled()) return false
                        onToken(piece)
                        if (params.stop.isNotEmpty()) {
                            tail.append(piece)
                            if (tail.length > 256) tail.delete(0, tail.length - 256)
                            if (params.stop.any { tail.endsWith(it) }) return false
                        }
                        return true
                    }
                }
                val a = adv()
                val n = LlamaNative.nativeGenerate(h, prompt, params.maxTokens, params.temperature, params.topP, a.topK, a.minP, a.repeatPenalty, cb)
                lastUsedAt = System.currentTimeMillis()
                lastRun = metrics()
                return when {
                    n >= 0 -> Result.success(Unit)
                    n == -2 -> Result.failure(IllegalStateException("最新这条消息本身就超过了模型的上下文（${nCtx} token），请缩短内容，或在【模型】页调大本地上下文"))
                    else -> Result.failure(IllegalStateException(LlamaNative.nativeLastError().ifBlank { "生成失败" }))
                }
            }
        } finally {
            busy = false
        }
    }

    override fun unload() {
        stopRequested = true // 让正在进行的生成尽快结束，再释放
        synchronized(lock) {
            val h = handle
            handle = 0L
            lastModelFile = null
            idleUnloaded = false
            if (h != 0L) LlamaNative.nativeFree(h)
        }
    }
}
