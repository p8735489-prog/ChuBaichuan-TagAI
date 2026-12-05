package Shirakawa.LocalCueWord.lan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import Shirakawa.LocalCueWord.ml.TaggerEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 服务端把"打标"能力交给外部实现（由前台服务持有 TaggerEngine）。 */
interface LanTagProvider {
    fun models(): List<TaggerEngine.ModelConfig>
    fun tag(bitmap: Bitmap, modelId: String?, threshold: Float): TagResult
}

data class TagResult(val modelId: String, val tags: List<TaggerEngine.Tag>)

/**
 * 极简 HTTP 服务（无第三方依赖）。
 *
 * 路由：
 * - GET  /api/health           健康检查（不需要口令）
 * - GET  /api/models           列出可用打标模型
 * - POST /api/tag              打标：body 为图片原始字节，或 JSON {"image_base64","model","threshold"}
 *
 * 鉴权：开启局域网访问时，除 health 外都需要 X-Token（或 Authorization: Bearer）请求头；
 * 不再接受 ?token= 查询参数（会进入各类访问日志 / 浏览器历史）。
 * 仅本机时不需要口令，只绑定 127.0.0.1，并校验 Host 头，防 DNS 重绑定。
 * 限制：线程池有界、队列有界、同时连接数有上限、按来源 IP 限频、认证失败会临时封禁、请求头数量与耗时有上限。
 * 注意：局域网模式是明文 HTTP（没有 TLS），口令可被同一网络里的人嗅探，只应在可信网络使用。
 *
 * 安全：不返回任何 CORS 头，浏览器里的网页无法跨域调用本服务（防止恶意网页扫描本机端口）。
 */
class LanApiServer(
    private val port: Int,
    val allowLan: Boolean,
    val token: String,
    private val provider: LanTagProvider
) {
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    // 有界线程池：4 个工作线程 + 8 个排队位，再多就直接回 503，而不是无限堆积
    private val pool: ExecutorService = ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8))
    private val activeConns = AtomicInteger(0)
    private class Bucket { var windowStart = 0L; var count = 0; var failCount = 0; var blockedUntil = 0L }
    private val buckets = ConcurrentHashMap<String, Bucket>()

    /** 按来源 IP 限频：每 10 秒最多 60 次请求；认证连续失败 5 次封禁 60 秒。返回 true 表示放行。 */
    private fun allowRequest(ip: String): Boolean {
        val now = System.currentTimeMillis()
        if (buckets.size > 1024) buckets.entries.removeIf { now - it.value.windowStart > 60_000 && it.value.blockedUntil < now }
        val b = buckets.getOrPut(ip) { Bucket() }
        synchronized(b) {
            if (now < b.blockedUntil) return false
            if (now - b.windowStart > 10_000) { b.windowStart = now; b.count = 0 }
            b.count++
            return b.count <= 60
        }
    }
    private fun recordAuth(ip: String, ok: Boolean) {
        val b = buckets.getOrPut(ip) { Bucket() }
        synchronized(b) {
            if (ok) { b.failCount = 0 } else if (++b.failCount >= 5) { b.blockedUntil = System.currentTimeMillis() + 60_000; b.failCount = 0 }
        }
    }

    @Volatile
    private var running = false

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        val bindAddr = if (allowLan) InetAddress.getByName("0.0.0.0") else InetAddress.getLoopbackAddress()
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bindAddr, port), 16)
        serverSocket = ss
        running = true
        acceptThread = Thread({ acceptLoop(ss) }, "lan-api-accept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "listening on ${bindAddr.hostAddress}:$port (lan=$allowLan)")
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running && !ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                break
            }
            // 同时连接数上限；超出就快速拒绝，不占线程
            if (activeConns.incrementAndGet() > MAX_CONNECTIONS) {
                activeConns.decrementAndGet()
                rejectBusy(socket)
                continue
            }
            try {
                pool.execute { try { handle(socket) } finally { activeConns.decrementAndGet() } }
            } catch (e: RejectedExecutionException) {
                activeConns.decrementAndGet()
                rejectBusy(socket)
            } catch (e: Exception) {
                activeConns.decrementAndGet()
                runCatching { socket.close() }
            }
        }
    }

    private fun rejectBusy(socket: Socket) {
        runCatching {
            socket.soTimeout = 1000
            val body = "{\"error\":\"server busy\"}".toByteArray(Charsets.UTF_8)
            val o = socket.getOutputStream()
            o.write("HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
            o.write(body); o.flush()
        }
        runCatching { socket.close() }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            val out = s.getOutputStream()
            val ip = s.inetAddress?.hostAddress ?: "?"
            try {
                if (!allowRequest(ip)) {
                    writeJson(out, 429, error("too many requests"))
                    return
                }
                s.soTimeout = 20_000
                val deadline = System.currentTimeMillis() + 30_000
                val input = BufferedInputStream(s.getInputStream())

                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    writeJson(out, 400, error("bad request line"))
                    return
                }
                val method = parts[0].uppercase()
                val target = parts[1]

                val headers = HashMap<String, String>()
                while (true) {
                    // 慢速攻击防护：请求头总耗时、数量都有上限
                    if (System.currentTimeMillis() > deadline || headers.size >= MAX_HEADERS) {
                        writeJson(out, 400, error("bad request headers"))
                        return
                    }
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }

                if (method == "OPTIONS") {
                    // 不提供 CORS，预检请求直接 204 且不带 Access-Control-* 头，浏览器会拒绝后续请求。
                    writeResponse(out, 204, "text/plain; charset=utf-8", ByteArray(0))
                    return
                }

                // 仅本机模式校验 Host：恶意网页通过 DNS 重绑定把域名指向 127.0.0.1 时，Host 不会是本机地址
                if (!allowLan) {
                    val host = (headers["host"] ?: "").substringBefore(':').lowercase()
                    if (host != "127.0.0.1" && host != "localhost" && host != "[::1]") {
                        writeJson(out, 403, error("forbidden host"))
                        return
                    }
                }
                val path = target.substringBefore('?')
                val query = parseQuery(target.substringAfter('?', ""))

                if (method == "GET" && path == "/api/health") {
                    writeJson(
                        out, 200,
                        JSONObject()
                            .put("ok", true)
                            .put("port", port)
                            .put("lan", allowLan)
                            .put("auth_required", allowLan)
                    )
                    return
                }

                // 先鉴权再读 body，避免未授权方白白占用内存和线程。
                if (allowLan) {
                    val ok = isAuthorized(headers)
                    recordAuth(ip, ok)
                    if (!ok) {
                        writeJson(out, 401, error("invalid or missing token (X-Token)"))
                        return
                    }
                }

                val chunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (!chunked && contentLength > MAX_BODY_BYTES) {
                    writeJson(out, 413, error("payload too large"))
                    return
                }
                // curl 等客户端发送较大 body 前会带 Expect: 100-continue，需要先应答，否则会白等 1 秒。
                if (headers["expect"]?.lowercase() == "100-continue" && (chunked || contentLength > 0)) {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                val body = if (chunked) readChunked(input) else readBody(input, contentLength)
                if (body == null) {
                    writeJson(out, 413, error("payload too large"))
                    return
                }

                when {
                    method == "GET" && path == "/api/models" -> handleModels(out)
                    method == "POST" && path == "/api/tag" -> handleTag(out, headers, query, body)
                    else -> writeJson(out, 404, error("not found: $method $path"))
                }
            } catch (e: Throwable) {
                // Throwable：连 OutOfMemoryError 也要回一个明确的错误，而不是让客户端干等到断开。
                Log.w(TAG, "request failed", e)
                val status = if (e is IllegalArgumentException) 400 else 500
                runCatching { writeJson(out, status, error(e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        if (token.isEmpty()) return false
        val given = headers["x-token"] ?: headers["authorization"]?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)?.trim() ?: return false
        // 常量时间比较，避免通过响应时间猜口令。
        return MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
    }

    private fun handleModels(out: OutputStream) {
        val arr = JSONArray()
        provider.models().forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.displayName).put("builtin", it.isBuiltIn))
        }
        writeJson(out, 200, JSONObject().put("models", arr))
    }

    private class TagRequest(val image: ByteArray, val modelId: String?, val threshold: Float)

    /** 解析打标请求；格式不对时抛异常，由调用方转成 400。 */
    private fun parseTagRequest(
        headers: Map<String, String>,
        query: Map<String, String>,
        body: ByteArray
    ): TagRequest {
        val contentType = headers["content-type"]?.lowercase() ?: ""
        return if (contentType.startsWith("application/json")) {
            val json = JSONObject(String(body, Charsets.UTF_8))
            val raw = json.optString("image_base64", "")
            require(raw.isNotEmpty()) { "image_base64 is required" }
            TagRequest(
                image = Base64.decode(raw.substringAfter("base64,", raw), Base64.DEFAULT),
                modelId = json.optString("model", "").ifBlank { null },
                threshold = json.optDouble("threshold", DEFAULT_THRESHOLD.toDouble()).toFloat()
            )
        } else {
            TagRequest(
                image = body,
                modelId = query["model"]?.ifBlank { null },
                threshold = query["threshold"]?.toFloatOrNull() ?: DEFAULT_THRESHOLD
            )
        }
    }

    private fun handleTag(
        out: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        body: ByteArray
    ) {
        val req = try {
            parseTagRequest(headers, query, body)
        } catch (e: Exception) {
            // JSON 格式错误、base64 非法等都属于客户端问题
            writeJson(out, 400, error("bad request body: ${e.message}"))
            return
        }
        if (req.image.isEmpty()) {
            writeJson(out, 400, error("empty image body"))
            return
        }
        val bitmap = decodeBitmap(req.image)
        if (bitmap == null) {
            writeJson(out, 400, error("invalid image"))
            return
        }

        val result = try {
            provider.tag(bitmap, req.modelId, req.threshold.coerceIn(0f, 1f))
        } catch (e: IllegalArgumentException) {
            writeJson(out, 400, error(e.message ?: "bad request"))
            return
        } catch (e: Exception) {
            Log.w(TAG, "tag failed", e)
            writeJson(out, 500, error(e.message ?: "inference failed"))
            return
        } finally {
            bitmap.recycle()
        }

        val sorted = result.tags.sortedByDescending { it.score }
        val tagArr = JSONArray()
        sorted.forEach {
            tagArr.put(
                JSONObject()
                    .put("name", it.name)
                    .put("score", it.score.toDouble())
                    .put("category", it.category)
            )
        }
        writeJson(
            out, 200,
            JSONObject()
                .put("model", result.modelId)
                .put("count", sorted.size)
                .put("tags", tagArr)
                .put("text", sorted.joinToString(", ") { it.name })
        )
    }

    /** 先读尺寸再降采样，避免超大图片（如 100MP 照片）直接解码导致 OOM。 */
    private fun decodeBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    // ---------- 底层 IO ----------

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                buf.write(b)
                if (buf.size() > MAX_LINE_BYTES) break
            }
        }
        return buf.toString(Charsets.UTF_8.name())
    }

    private fun readBody(input: InputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) break
            read += n
        }
        return if (read == length) body else body.copyOf(read)
    }

    /** 解析 Transfer-Encoding: chunked；超过大小上限返回 null。 */
    private fun readChunked(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: throw IllegalArgumentException("truncated chunked body")
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalArgumentException("bad chunk size")
            if (size < 0) throw IllegalArgumentException("bad chunk size")
            if (size == 0) {
                // 跳过可选的 trailer，直到空行
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }
                return buf.toByteArray()
            }
            if (buf.size().toLong() + size > MAX_BODY_BYTES) return null
            buf.write(readBody(input, size))
            readLine(input) // 每个 chunk 末尾的 CRLF
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun error(message: String) = JSONObject().put("error", message)

    private fun writeJson(out: OutputStream, status: Int, json: JSONObject) {
        writeResponse(out, status, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeResponse(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            413 -> "Payload Too Large"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    companion object {
        private const val TAG = "LanApiServer"
        private const val MAX_BODY_BYTES = 12 * 1024 * 1024
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_HEADERS = 64
        private const val MAX_CONNECTIONS = 12
        private const val MAX_IMAGE_SIDE = 2048
        private const val DEFAULT_THRESHOLD = 0.35f
    }
}
