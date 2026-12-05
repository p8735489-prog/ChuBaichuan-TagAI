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
    external fun nativeLoad(path: String, nCtx: Int, nThreads: Int, device: String, vocabOnly: Boolean, gpuLayers: Int, loadMode: Int, repack: Int): Long
    external fun nativeFree(handle: Long)
    external fun nativeApplyTemplate(handle: Long, roles: Array<String>, contents: Array<String>): String
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, temperature: Float, topP: Float, topK: Int, repeatPenalty: Float, callback: PieceCallback): Int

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
/** 本地推理的高级参数。gpuLayers<0 = 自动；loadMode：-1 默认 / 0 不映射 / 1 mmap / 2 mlock / 3 mmap+mlock；repack：-1 默认 / 0 关 / 1 开。 */
data class LlamaAdvanced(
    val gpuLayers: Int = -1,
    val loadMode: Int = -1,
    val repack: Int = -1,
    val topK: Int = 40,
    val repeatPenalty: Float = 1.0f
)

class LlamaCppEngine(
    private val threads: () -> Int,
    private val device: () -> String,
    private val contextSize: () -> Int = { 4096 },
    private val adv: () -> LlamaAdvanced = { LlamaAdvanced() }
) : LlmEngine {
    override val name: String = "llama.cpp"
    override val isAvailable: Boolean get() = LlamaNative.ensureLoaded()

    private val lock = Any()
    @Volatile private var handle = 0L
    @Volatile private var stopRequested = false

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
            var h = LlamaNative.nativeLoad(modelFile.absolutePath, contextSize(), threads(), chosen ?: "", false, adv().gpuLayers, adv().loadMode, adv().repack)
            if (h == 0L && chosen != null) { // 加速设备加载失败（驱动、量化格式不支持很常见）：自动退回 CPU 再试一次
                val why = LlamaNative.nativeLastError()
                h = LlamaNative.nativeLoad(modelFile.absolutePath, contextSize(), threads(), "", false, adv().gpuLayers, adv().loadMode, adv().repack)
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
        }
        return Result.success(Unit)
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<Unit> {
        stopRequested = false
        synchronized(lock) {
            val h = handle
            if (h == 0L) return Result.failure(IllegalStateException("模型尚未加载"))
            val roles = messages.map { if (it.role == ChatRole.SYSTEM) "system" else if (it.role == ChatRole.USER) "user" else "assistant" }.toTypedArray()
            val contents = messages.map { it.content }.toTypedArray()
            val prompt = LlamaNative.nativeApplyTemplate(h, roles, contents)
            if (prompt.isEmpty()) return Result.failure(IllegalStateException(LlamaNative.nativeLastError().ifBlank { "聊天模板失败" }))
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
            val n = LlamaNative.nativeGenerate(h, prompt, params.maxTokens, params.temperature, params.topP, adv().topK, adv().repeatPenalty, cb)
            return when {
                n >= 0 -> Result.success(Unit)
                n == -2 -> Result.failure(IllegalStateException("对话太长，超过了模型的上下文，请清空后重试"))
                else -> Result.failure(IllegalStateException(LlamaNative.nativeLastError().ifBlank { "生成失败" }))
            }
        }
    }

    override fun unload() {
        stopRequested = true // 让正在进行的生成尽快结束，再释放
        synchronized(lock) {
            val h = handle
            handle = 0L
            if (h != 0L) LlamaNative.nativeFree(h)
        }
    }
}
