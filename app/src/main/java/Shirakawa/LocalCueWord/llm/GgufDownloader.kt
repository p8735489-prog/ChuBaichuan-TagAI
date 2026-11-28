package Shirakawa.LocalCueWord.llm

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/** 下载进度。fileIndex 从 1 开始；total 未知时为 -1。 */
class DownloadProgress(
    val fileName: String,
    val fileIndex: Int,
    val fileCount: Int,
    val received: Long,
    val total: Long,
    val bytesPerSecond: Long
)

sealed class DownloadResult {
    class Success(val files: List<File>) : DownloadResult()
    class Failure(val message: String) : DownloadResult()
    object Cancelled : DownloadResult()
}

/** GGUF 文件格式相关的小工具。 */
object GgufFormat {
    private val MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())

    fun hasMagic(first4: ByteArray): Boolean = first4.size >= 4 && first4.copyOf(4).contentEquals(MAGIC)

    fun fileHasMagic(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val buf = ByteArray(4)
            var n = 0
            while (n < 4) {
                val r = input.read(buf, n, 4 - n)
                if (r < 0) break
                n += r
            }
            n == 4 && hasMagic(buf)
        }
    }.getOrDefault(false)
}

/**
 * GGUF 下载器：断点续传、重定向跟随、大小与格式校验、双源回退。
 *
 * 在后台线程调用 [download]；取消通过 isCancelled 回调，已下载的部分会保留（.part 文件），
 * 下次继续。
 *
 * 隐私：HF 令牌只发给 huggingface.co；重定向到 CDN 时不会带上。
 */
class GgufDownloader(
    private val authHeader: () -> String? = { null },
    private val urlFor: (HfSource, String, String) -> String = { s, repo, path -> HfApi.resolveUrl(s, repo, path) },
    private val retryDelayMs: Long = 1500L,
    private val attemptsPerSource: Int = 2
) {
    private class DownloadCancelled : Exception()

    /** 重试也没用的错误（如 403、文件格式不对），当前源直接放弃。 */
    private class NoRetry(message: String) : IOException(message)

    fun download(
        repoId: String,
        variant: HfGgufVariant,
        source: HfSource,
        targetDir: File,
        onProgress: (DownloadProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): DownloadResult {
        try {
            HfApi.requireValidRepoId(repoId)
            variant.files.forEach { require(HfApi.isSafeRelativePath(it.path)) { "文件路径不安全: ${it.path}" } }
            if (!targetDir.isDirectory && !targetDir.mkdirs()) return DownloadResult.Failure("无法创建目录: ${targetDir.path}")
        } catch (e: IllegalArgumentException) {
            return DownloadResult.Failure(e.message ?: "参数不正确")
        }

        // 存储空间预检：还需要下载的字节数 + 64MB 余量
        val alreadyHave = variant.files.sumOf { f ->
            val dest = File(targetDir, localName(f.path))
            if (dest.isFile) dest.length() else File(targetDir, localName(f.path) + ".part").let { if (it.isFile) it.length() else 0L }
        }
        val needed = (variant.totalBytes - alreadyHave).coerceAtLeast(0L) + 64L * 1024 * 1024
        if (variant.totalBytes > 0 && targetDir.usableSpace < needed) {
            return DownloadResult.Failure("存储空间不足：还需要约 ${formatBytes(needed)}，可用 ${formatBytes(targetDir.usableSpace)}")
        }

        val results = ArrayList<File>()
        variant.files.forEachIndexed { index, file ->
            val dest = File(targetDir, localName(file.path))
            // 已经完整下载过的直接跳过
            if (dest.isFile && (file.sizeBytes <= 0 || dest.length() == file.sizeBytes) && GgufFormat.fileHasMagic(dest)) {
                onProgress(DownloadProgress(file.fileName, index + 1, variant.files.size, dest.length(), dest.length(), 0))
                results += dest
                return@forEachIndexed
            }
            var lastError = "未知错误"
            var done = false
            for (src in listOf(source, source.other)) {
                var attempt = 0
                while (attempt < attemptsPerSource && !done) {
                    attempt++
                    try {
                        if (isCancelled()) return DownloadResult.Cancelled
                        val url = urlFor(src, repoId, file.path)
                        downloadOne(url, dest, file, index + 1, variant.files.size, onProgress, isCancelled)
                        done = true
                    } catch (e: DownloadCancelled) {
                        return DownloadResult.Cancelled
                    } catch (e: NoRetry) {
                        lastError = "${src.label}: ${e.message}"
                        break
                    } catch (e: IOException) {
                        lastError = "${src.label}: ${e.message}"
                        if (attempt < attemptsPerSource) sleepUnlessCancelled(retryDelayMs * attempt, isCancelled)
                    }
                }
                if (done) break
            }
            if (!done) {
                return if (isCancelled()) DownloadResult.Cancelled else DownloadResult.Failure(lastError)
            }
            results += dest
        }
        return DownloadResult.Success(results)
    }

    private fun downloadOne(
        url: String,
        dest: File,
        info: HfGgufFile,
        index: Int,
        count: Int,
        onProgress: (DownloadProgress) -> Unit,
        isCancelled: () -> Boolean
    ) {
        val part = File(dest.parentFile, dest.name + ".part")
        val expected = info.sizeBytes
        var start = part.length()
        if (expected > 0 && start > expected) {
            part.delete()
            start = 0
        }

        if (!(expected > 0 && start == expected)) {
            var conn = open(url, start)
            try {
                var code = conn.responseCode
                // 续传失败（416 位置超出，或 206 的 Content-Range 与本地对不上）：
                // 丢弃缓存，不带 Range 从头请求一次；真正的原因（比如服务器文件大小不对）交给后面的校验去报。
                val badResume = start > 0 && (code == 416 ||
                    (code == 206 && parseContentRange(conn.getHeaderField("Content-Range"))?.first != start))
                if (badResume) {
                    conn.disconnect()
                    part.delete()
                    start = 0
                    conn = open(url, 0)
                    code = conn.responseCode
                }
                var append = false
                var total = expected
                when (code) {
                    200 -> {
                        // 服务器没理会 Range，从头开始
                        start = 0
                        if (total <= 0) total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    }
                    206 -> {
                        val range = parseContentRange(conn.getHeaderField("Content-Range"))
                        if (range == null || range.first != start) {
                            part.delete()
                            throw IOException("续传位置与服务器不一致，已清除缓存，请重试")
                        }
                        append = true
                        if (total <= 0) total = range.second
                    }
                    416 -> throw IOException("服务器拒绝了下载请求（HTTP 416）")
                    401, 403 -> throw NoRetry("没有访问权限（HTTP $code），该仓库可能需要登录或同意协议")
                    404 -> throw NoRetry("文件不存在（HTTP 404）")
                    else -> {
                        val msg = "下载失败（HTTP $code）"
                        if (code in 400..499 && code != 408 && code != 429) throw NoRetry(msg) else throw IOException(msg)
                    }
                }

                var received = start
                val startedAt = System.currentTimeMillis()
                var lastReport = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (isCancelled()) throw DownloadCancelled()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            received += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 250) {
                                lastReport = now
                                val speed = (received - start) * 1000 / (now - startedAt).coerceAtLeast(1)
                                onProgress(DownloadProgress(info.fileName, index, count, received, total, speed))
                            }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }

        val finalSize = part.length()
        if (expected > 0 && finalSize != expected) {
            // 偏大说明内容有问题，清掉重来；偏小说明被中断，保留以便续传
            if (finalSize > expected) part.delete()
            throw IOException("文件大小不符：应为 ${formatBytes(expected)}，实际 ${formatBytes(finalSize)}")
        }
        if (!GgufFormat.fileHasMagic(part)) {
            part.delete()
            throw NoRetry("下载到的内容不是 GGUF 文件（可能是网页错误页，或需要登录）")
        }
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
        onProgress(DownloadProgress(info.fileName, index, count, dest.length(), dest.length(), 0))
    }

    /** 手动跟随重定向：保留 Range，令牌只发给 huggingface.co，只允许 http/https。 */
    private fun open(url: String, rangeStart: Long): HttpURLConnection {
        var current = url
        repeat(MAX_REDIRECTS) {
            val scheme = runCatching { URI(current).scheme }.getOrNull()?.lowercase()
            if (scheme != "http" && scheme != "https") throw NoRetry("不支持的下载地址协议: $scheme")
            val conn = (URI(current).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "ChuBaichuan-TagAI/1.0 (Android)")
                setRequestProperty("Accept", "*/*")
                // 不让服务器压缩：压缩后字节数和文件大小对不上，续传也会错位
                setRequestProperty("Accept-Encoding", "identity")
                if (rangeStart > 0) setRequestProperty("Range", "bytes=$rangeStart-")
                if (HfApi.hostOf(current) == "huggingface.co") authHeader()?.let { setRequestProperty("Authorization", it) }
            }
            val code = conn.responseCode
            if (code in REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("重定向缺少 Location")
                current = URI(current).resolve(location).toString()
            } else {
                return conn
            }
        }
        throw IOException("重定向次数过多")
    }

    private fun sleepUnlessCancelled(ms: Long, isCancelled: () -> Boolean) {
        var left = ms
        while (left > 0 && !isCancelled()) {
            val step = minOf(left, 200L)
            Thread.sleep(step)
            left -= step
        }
    }

    companion object {
        private const val MAX_REDIRECTS = 8
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /** 仓库里的相对路径转成本地文件名（子目录用下划线连接，避免同名冲突和路径穿越）。 */
        fun localName(path: String): String = path.replace('/', '_')

        /** 解析 "bytes 100-999/1000" -> (100, 1000)。 */
        fun parseContentRange(header: String?): Pair<Long, Long>? {
            val m = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").find(header ?: return null) ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val total = m.groupValues[3].toLongOrNull() ?: -1L
            return start to total
        }

        fun formatBytes(bytes: Long): String = when {
            bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1L shl 30).toDouble())
            bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1L shl 20).toDouble())
            bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%.0f KB", bytes / (1L shl 10).toDouble())
            else -> "$bytes B"
        }
    }
}
