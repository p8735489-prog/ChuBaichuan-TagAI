package Shirakawa.LocalCueWord.llm

import java.io.File
import java.io.IOException
import java.io.InputStream

/** 本地已有的一个 GGUF 模型文件。repoId 为空表示是用户手动导入的。 */
data class LocalGguf(val file: File, val repoId: String) {
    val name: String get() = file.name
    val sizeBytes: Long get() = file.length()
    val quant: String? get() = HfGgufFile(file.name, sizeBytes).quant

    /** 文件头里的架构（缓存）。语音 / 嵌入 / 视觉编码器等不是对话模型，会被过滤。 */
    val arch: String? by lazy { GgufInfo.architecture(file) }
    val isChat: Boolean get() = GgufInfo.isChatArch(arch)
    /** 自带视觉（架构带视觉且旁边有 mmproj）。 */
    val hasVision: Boolean get() = GgufInfo.hasVision(file, arch)

    /** 分片模型只有第 1 片能作为加载入口，其余分片由引擎按命名规则自动找到。 */
    val isLoadable: Boolean
        get() {
            val f = HfGgufFile(file.name, sizeBytes)
            return !f.isMmproj && (!f.isShard || f.shardIndex == 1)
        }
}

/**
 * 本地 GGUF 模型库，目录结构：
 *   root/<作者>__<仓库>/<文件>.gguf     从 Hugging Face 下载的
 *   root/imported/<文件>.gguf           手动导入的
 */
class GgufLibrary(val rootDir: File) {

    fun repoDir(repoId: String): File {
        HfApi.requireValidRepoId(repoId)
        return File(rootDir, repoId.substringBefore('/') + "__" + repoId.substringAfter('/'))
    }

    val importDir: File get() = File(rootDir, IMPORTED_DIR)

    /** 列出所有可用模型（不含 .part 临时文件）。 */
    fun list(): List<LocalGguf> {
        val dirs = rootDir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.flatMap { dir ->
            val repo = if (dir.name == IMPORTED_DIR) "" else dir.name.replaceFirst("__", "/")
            (dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) } ?: emptyArray())
                .map { LocalGguf(it, repo) }
        }.sortedWith(compareBy({ it.repoId }, { it.name }))
    }

    /** 删除一个模型；如果是分片，同组分片一起删。 */
    fun delete(model: LocalGguf): Boolean {
        if (!isInside(model.file)) return false
        val f = HfGgufFile(model.file.name, model.sizeBytes)
        val targets = if (f.isShard) {
            (model.file.parentFile?.listFiles() ?: emptyArray()).filter {
                val o = HfGgufFile(it.name, it.length())
                o.isShard && o.shardGroupKey == f.shardGroupKey
            }
        } else listOf(model.file)
        return targets.map { it.delete() }.all { it }
    }

    /** 清理下载中断留下的 .part 文件，返回清理的字节数。 */
    fun clearPartials(): Long {
        var freed = 0L
        rootDir.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.forEach {
            freed += it.length()
            it.delete()
        }
        return freed
    }

    /**
     * 导入一个外部 GGUF（从系统文件选择器拿到的流）。会校验文件头，不是 GGUF 就不保存。
     * @param displayName 原始文件名，会被清洗成安全的文件名
     */
    fun importStream(
        displayName: String,
        input: InputStream,
        onProgress: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result<File> = runCatching {
        val safe = sanitizeFileName(displayName)
        if (!safe.endsWith(".gguf", ignoreCase = true)) throw IOException("只支持 .gguf 文件")
        importDir.mkdirs()
        val dest = File(importDir, safe)
        val part = File(importDir, "$safe.part")
        try {
            part.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                var total = 0L
                while (true) {
                    if (isCancelled()) throw IOException("已取消")
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                    onProgress(total)
                }
            }
            if (!GgufFormat.fileHasMagic(part)) throw IOException("这不是有效的 GGUF 文件")
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
            }
            dest
        } finally {
            if (part.exists()) part.delete()
        }
    }

    private fun isInside(file: File): Boolean {
        val root = rootDir.canonicalPath + File.separator
        return file.canonicalPath.startsWith(root)
    }

    companion object {
        const val IMPORTED_DIR = "imported"

        /** 去掉路径分隔符和控制字符，限制长度。 */
        fun sanitizeFileName(name: String): String {
            val cleaned = name.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[\\u0000-\\u001F<>:\"|?*]"), "_")
                .trim()
                .trimStart('.')
            return cleaned.take(180).ifEmpty { "model.gguf" }
        }
    }
}
