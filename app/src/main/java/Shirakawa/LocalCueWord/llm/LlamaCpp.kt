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

    external fun nativeLastError(): String
    external fun nativeSystemInfo(): String
    external fun nativeSupportsGpu(): Boolean
    external fun nativeLoad(path: String, nCtx: Int, nThreads: Int, nGpuLayers: Int, vocabOnly: Boolean): Long
    external fun nativeFree(handle: Long)
    external fun nativeApplyTemplate(handle: Long, roles: Array<String>, contents: Array<String>): String
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, temperature: Float, topP: Float, callback: PieceCallback): Int

    fun supportsGpu(): Boolean = ensureLoaded() && runCatching { nativeSupportsGpu() }.getOrDefault(false)
}

/**
 * 真正的本地推理引擎：llama.cpp（CPU，构建时探测到 Vulkan 则带 GPU）。
 * device：auto / cpu / gpu / npu。NPU（高通 Hexagon）需要 Hexagon SDK，这个构建没有，会回落到 GPU 或 CPU。
 */
class LlamaCppEngine(
    private val threads: () -> Int,
    private val device: () -> String,
    private val contextSize: () -> Int = { 4096 }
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
            val wantGpu = device() == "gpu" || device() == "npu" || device() == "auto"
            val gpu = wantGpu && LlamaNative.supportsGpu()
            val layers = if (gpu) 99 else 0
            var h = LlamaNative.nativeLoad(modelFile.absolutePath, contextSize(), threads(), layers, false)
            var note = if (gpu) "GPU (Vulkan)" else "CPU"
            if (h == 0L && gpu) { // GPU 加载失败（驱动不兼容很常见）：自动退回 CPU 再试一次
                h = LlamaNative.nativeLoad(modelFile.absolutePath, contextSize(), threads(), 0, false)
                note = "CPU（GPU 初始化失败，已自动回落）"
            }
            if (h == 0L) return Result.failure(IllegalStateException(LlamaNative.nativeLastError().ifBlank { "模型加载失败" }))
            if (device() == "npu") note += "；NPU 需要 Hexagon SDK，本构建未包含"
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
            val n = LlamaNative.nativeGenerate(h, prompt, params.maxTokens, params.temperature, params.topP, cb)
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
