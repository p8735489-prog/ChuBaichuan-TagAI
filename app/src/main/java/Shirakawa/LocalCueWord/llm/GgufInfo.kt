package Shirakawa.LocalCueWord.llm

import java.io.DataInputStream
import java.io.File

/** 读 GGUF 文件头里的 general.architecture，用来判断它是不是对话模型、有没有视觉。只读文件头，很快。 */
object GgufInfo {
    /** 不是文字对话的架构（语音、嵌入、视觉编码器等）。 */
    private val NON_CHAT_ARCH = Regex("(asr|whisper|wav|tts|clip|siglip|bert|t5encoder|rerank|vae|flux|sd|audio|speech)", RegexOption.IGNORE_CASE)

    /** 自带视觉的架构（需要同目录的 mmproj 投影文件才能真正看图）。 */
    private val VISION_ARCH = Regex("(vl|vision|llava|gemma3|mllama|pixtral|minicpmv|internvl|glm4v|smolvlm|idefics)", RegexOption.IGNORE_CASE)

    fun architecture(file: File): String? = runCatching {
        DataInputStream(file.inputStream().buffered(1 shl 16)).use { d ->
            fun u32() = Integer.reverseBytes(d.readInt()).toLong() and 0xFFFFFFFFL
            fun u64() = java.lang.Long.reverseBytes(d.readLong())
            fun str(): String { val n = u64().toInt(); require(n in 0..(1 shl 20)); val b = ByteArray(n); d.readFully(b); return String(b, Charsets.UTF_8) }
            fun skip(type: Int) {
                when (type) {
                    0, 1, 7 -> d.skipBytes(1)
                    2, 3 -> d.skipBytes(2)
                    4, 5, 6 -> d.skipBytes(4)
                    8 -> str()
                    9 -> { val et = u32().toInt(); val n = u64(); for (i in 0 until n) skip(et) }
                    10, 11, 12 -> d.skipBytes(8)
                    else -> error("bad type")
                }
            }
            val magic = ByteArray(4); d.readFully(magic)
            require(String(magic) == "GGUF")
            u32(); u64()
            val kv = u64()
            for (i in 0 until kv) {
                val key = str(); val type = u32().toInt()
                if (key == "general.architecture" && type == 8) return@runCatching str()
                skip(type)
            }
            null
        }
    }.getOrNull()

    fun isChatArch(arch: String?): Boolean = arch == null || !NON_CHAT_ARCH.containsMatchIn(arch)

    /** 架构带视觉，并且旁边有 mmproj 文件。 */
    fun hasVision(model: File, arch: String? = architecture(model)): Boolean {
        val dir = model.parentFile ?: return false
        val hasProj = dir.listFiles()?.any { it.name.contains("mmproj", ignoreCase = true) && it.name.endsWith(".gguf", true) } == true
        return hasProj || (arch != null && VISION_ARCH.containsMatchIn(arch) && hasProj)
    }

    fun visionArch(arch: String?): Boolean = arch != null && VISION_ARCH.containsMatchIn(arch)
}
