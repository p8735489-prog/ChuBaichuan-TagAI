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
    private val attemptsPerSource: Int = 2,
    /** 每个文件使用的连接数；大于 1 时分段并行下载（服务器不支持 Range 会自动退回单线程）。 */
    private val threads: () -> Int = { 1 },
    /** 并行时每段至少多大，文件太小就不拆。 */
    private val minSegmentBytes: Long = 8L * 1024 * 1024
) {
    private class DownloadCancelled : Exception()

    /**
     * 在辅助线程里执行会阻塞的网络操作（建立连接、读数据），本线程每 200ms 看一次是否被取消。
     * 为什么不直接从别的线程 disconnect()：HttpURLConnection 的读取和关闭共用一把锁，
     * 读取卡住时 disconnect() 也会跟着卡住。这里取消时直接放弃卡住的那次读取（它会在超时后自己结束）。
     */
    private fun <T> runCancellable(exec: java.util.concurrent.ExecutorService, isCancelled: () -> Boolean, block: () -> T): T {
        val future = exec.submit(java.util.concurrent.Callable { block() })
        while (true) {
            try {
                return future.get(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                if (isCancelled()) {
                    future.cancel(true)
                    throw DownloadCancelled()
                }
            } catch (e: java.util.concurrent.ExecutionException) {
                when (val c = e.cause) {
                    is IOException -> throw c
                    is RuntimeException -> throw c
                    else -> throw IOException(c?.message ?: "网络错误")
                }
            }
        }
    }

    /** 断开连接放到后台线程做：读取卡住时 disconnect() 会等锁，不能让下载线程陪着等。 */
    private fun disconnectAsync(conn: HttpURLConnection) {
        Thread { runCatching { conn.disconnect() } }.apply { isDaemon = true; start() }
    }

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
                        if (isCancelled()) return DownloadResult.Cancelled
                        lastError = "${src.label}: ${e.message}"
                        break
                    } catch (e: IOException) {
                        // 用户暂停时我们主动断开了连接，读取会抛 IOException，这不是失败
                        if (isCancelled()) return DownloadResult.Cancelled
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
        val meta = File(dest.parentFile, dest.name + ".part.meta")
        val expected = info.sizeBytes
        val threadCount = threads().coerceAtLeast(1)
        var parallelDone = false
        if (expected > 0 && threadCount > 1) {
            parallelDone = tryParallel(url, dest, info, index, count, onProgress, isCancelled, threadCount)
        } else if (meta.exists()) {
            // 单线程不接管多线程预分配的文件，清掉重来
            meta.delete()
            part.delete()
        }
        var start = if (parallelDone) expected else part.length()
        if (expected > 0 && start > expected) {
            part.delete()
            start = 0
        }

        if (!(expected > 0 && start == expected)) {
            val exec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "gguf-net").apply { isDaemon = true } }
            var conn = runCancellable(exec, isCancelled) { open(url, start) }
            try {
                var code = conn.responseCode
                // 续传失败（416 位置超出，或 206 的 Content-Range 与本地对不上）：
                // 丢弃缓存，不带 Range 从头请求一次；真正的原因（比如服务器文件大小不对）交给后面的校验去报。
                val badResume = start > 0 && (code == 416 ||
                    (code == 206 && parseContentRange(conn.getHeaderField("Content-Range"))?.first != start))
                if (badResume) {
                    disconnectAsync(conn)
                    part.delete()
                    start = 0
                    conn = runCancellable(exec, isCancelled) { open(url, 0) }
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
                // 不用 use{} 关输入流：读取卡住时 close() 会等锁，由 disconnectAsync 在后台关
                val input = conn.inputStream
                run {
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (isCancelled()) throw DownloadCancelled()
                            val n = runCancellable(exec, isCancelled) { input.read(buf) }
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
                exec.shutdownNow()
                disconnectAsync(conn)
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

    private class RangeUnsupported : IOException("服务器不支持分段下载")

    private fun readMeta(meta: File): List<Long>? = runCatching {
        meta.readText().trim().split(' ').map { it.toLong() }
    }.getOrNull()

    private fun saveMeta(meta: File, size: Long, n: Int, done: java.util.concurrent.atomic.AtomicLongArray) {
        runCatching {
            val text = buildString {
                append(size).append(' ').append(n)
                for (i in 0 until n) append(' ').append(done.get(i))
            }
            val tmp = File(meta.parentFile, meta.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(meta)) { meta.writeText(text); tmp.delete() }
        }
    }

    /**
     * 分段并行下载到预分配的 .part 文件里，进度记在 .part.meta，暂停后能接着下。
     * 返回 true 表示整个文件已下完；false 表示不适合并行（太小、服务器不支持 Range、
     * 已有单线程留下的 .part），由调用方走单线程。
     */
    private fun tryParallel(
        url: String,
        dest: File,
        info: HfGgufFile,
        index: Int,
        count: Int,
        onProgress: (DownloadProgress) -> Unit,
        isCancelled: () -> Boolean,
        threadCount: Int
    ): Boolean {
        val size = info.sizeBytes
        val part = File(dest.parentFile, dest.name + ".part")
        val meta = File(dest.parentFile, dest.name + ".part.meta")
        val n = minOf(threadCount.toLong(), size / minSegmentBytes.coerceAtLeast(1)).toInt()
        if (n < 2) {
            if (meta.exists()) { meta.delete(); part.delete() }
            return false
        }
        // 已有单线程留下的 .part（没有 meta）：继续用单线程，别破坏它
        if (!meta.exists() && part.isFile && part.length() > 0) return false

        val segLen = (size + n - 1) / n
        fun segBegin(i: Int) = i * segLen
        fun segSize(i: Int) = minOf(segLen, size - i * segLen)

        val done = java.util.concurrent.atomic.AtomicLongArray(n)
        var resumed = false
        val saved = if (meta.exists()) readMeta(meta) else null
        if (saved != null && saved.size == n + 2 && saved[0] == size && saved[1] == n.toLong() && part.length() == size) {
            for (i in 0 until n) done.set(i, saved[i + 2].coerceIn(0L, segSize(i)))
            resumed = true
        }
        if (!resumed) {
            part.delete(); meta.delete()
            java.io.RandomAccessFile(part, "rw").use { it.setLength(size) }
        }

        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val received = java.util.concurrent.atomic.AtomicLong((0 until n).sumOf { done.get(it) })
        val conns = java.util.concurrent.atomic.AtomicReferenceArray<HttpURLConnection?>(n)
        val exec = java.util.concurrent.Executors.newFixedThreadPool(n) { r -> Thread(r, "gguf-seg").apply { isDaemon = true } }

        fun runSegment(i: Int) {
            val begin = segBegin(i)
            val len = segSize(i)
            var failures = 0
            while (!stop.get() && done.get(i) < len) {
                val before = done.get(i)
                try {
                    val from = begin + before
                    val conn = open(url, from, begin + len - 1)
                    conns.set(i, conn)
                    try {
                        when (val code = conn.responseCode) {
                            206 -> {
                                val r = parseContentRange(conn.getHeaderField("Content-Range"))
                                if (r == null || r.first != from) throw IOException("分段位置与服务器不一致")
                            }
                            200 -> throw RangeUnsupported()
                            401, 403 -> throw NoRetry("没有访问权限（HTTP $code），该仓库可能需要登录或同意协议")
                            404 -> throw NoRetry("文件不存在（HTTP 404）")
                            else -> {
                                val msg = "下载失败（HTTP $code）"
                                if (code in 400..499 && code != 408 && code != 429) throw NoRetry(msg) else throw IOException(msg)
                            }
                        }
                        java.io.RandomAccessFile(part, "rw").use { raf ->
                            raf.seek(from)
                            val input = conn.inputStream
                            val buf = ByteArray(128 * 1024)
                            while (!stop.get() && done.get(i) < len) {
                                val want = minOf(buf.size.toLong(), len - done.get(i)).toInt()
                                val r = input.read(buf, 0, want)
                                if (r < 0) break
                                if (stop.get()) break
                                raf.write(buf, 0, r)
                                done.addAndGet(i, r.toLong())
                                received.addAndGet(r.toLong())
                            }
                        }
                    } finally {
                        disconnectAsync(conn)
                    }
                    if (done.get(i) < len && !stop.get()) throw IOException("连接提前结束")
                } catch (e: RangeUnsupported) {
                    throw e
                } catch (e: NoRetry) {
                    throw e
                } catch (e: IOException) {
                    if (stop.get()) return
                    if (done.get(i) > before) failures = 0
                    failures++
                    if (failures >= 3) throw e
                    Thread.sleep(400L * failures)
                }
            }
        }

        val futures = (0 until n).map { i -> exec.submit { runSegment(i) } }
        val startedAt = System.currentTimeMillis()
        val startReceived = received.get()
        var lastReport = 0L
        var lastMeta = 0L
        try {
            while (true) {
                if (isCancelled()) throw DownloadCancelled()
                for (f in futures) {
                    if (f.isDone) {
                        try {
                            f.get()
                        } catch (e: java.util.concurrent.ExecutionException) {
                            throw e.cause ?: e
                        }
                    }
                }
                if (futures.all { it.isDone }) break
                Thread.sleep(100)
                val now = System.currentTimeMillis()
                if (now - lastReport >= 250) {
                    lastReport = now
                    val got = received.get()
                    val speed = (got - startReceived) * 1000 / (now - startedAt).coerceAtLeast(1)
                    onProgress(DownloadProgress(info.fileName, index, count, got, size, speed))
                }
                if (now - lastMeta >= 1000) {
                    lastMeta = now
                    saveMeta(meta, size, n, done)
                }
            }
        } catch (e: RangeUnsupported) {
            stop.set(true)
            part.delete(); meta.delete()
            return false
        } catch (e: Throwable) {
            stop.set(true)
            saveMeta(meta, size, n, done)
            throw e
        } finally {
            stop.set(true)
            exec.shutdownNow()
            for (i in 0 until n) conns.get(i)?.let { disconnectAsync(it) }
        }
        meta.delete()
        onProgress(DownloadProgress(info.fileName, index, count, size, size, 0))
        return true
    }

    /** 手动跟随重定向：保留 Range，令牌只发给 huggingface.co，只允许 http/https。 */
    private fun open(url: String, rangeStart: Long, rangeEnd: Long = -1L): HttpURLConnection {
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
                // 不复用连接：保持连接时 disconnect() 会先去读完剩余数据，卡住的下载就停不下来
                setRequestProperty("Connection", "close")
                if (rangeStart > 0 || rangeEnd >= 0) {
                    setRequestProperty("Range", "bytes=$rangeStart-" + if (rangeEnd >= 0) rangeEnd.toString() else "")
                }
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
