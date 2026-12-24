package com.workbuddy.netprobe

import android.telephony.TelephonyManager
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * 局域网 HTTP 服务：提供蜂窝信号读数与上下行测速端点。
 * 仅监听本地网络，不鉴权，请只在可信 Wi-Fi / 热点环境下使用。
 *
 * 请求头与请求体共用同一个 BufferedInputStream 逐字节读取，
 * 避免 BufferedReader 预读把 POST 请求体吞进缓冲区导致上传字节数失真。
 */
class LocalHttpServer(
    private val port: Int,
    private val telephonyManager: TelephonyManager,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile var latestSignal: JSONObject = JSONObject().put("rat", "unknown").put("ts", 0)
    @Volatile var lastError: String? = null

    /** 返回是否成功绑定端口 */
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val socket = ServerSocket(port, 50, InetAddress.getByName("0.0.0.0"))
            serverSocket = socket
            lastError = null
            pool.execute {
                while (running.get()) {
                    try {
                        val client = socket.accept()
                        pool.execute { handle(client) }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }
            true
        } catch (e: Exception) {
            running.set(false)
            lastError = "端口 $port 绑定失败：${e.message}"
            false
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 30000
                val input = BufferedInputStream(s.getInputStream(), 16384)
                val output = BufferedOutputStream(s.getOutputStream(), 16384)

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawPath = parts[1]
                val q = rawPath.indexOf('?')
                val path = if (q >= 0) rawPath.substring(0, q) else rawPath
                val query = if (q >= 0) rawPath.substring(q + 1) else ""

                var contentLength = 0
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                    }
                }

                when {
                    method == "OPTIONS" -> sendNoContent(output)
                    method == "GET" && path == "/api/signal" -> {
                        latestSignal = SignalCollector.snapshot(telephonyManager)
                        sendJson(output, latestSignal)
                    }
                    method == "GET" && path == "/api/cells" -> {
                        sendJson(output, SignalCollector.allCells(telephonyManager))
                    }
                    method == "GET" && path == "/api/ping" -> {
                        sendJson(output, JSONObject().put("ok", true).put("ts", System.currentTimeMillis()))
                    }
                    method == "GET" && path == "/api/speed/download" -> {
                        val size = param(query, "size")?.toIntOrNull()
                            ?.coerceIn(1024, 16 * 1024 * 1024) ?: 1048576
                        sendDownload(output, size)
                    }
                    method == "POST" && path == "/api/speed/upload" -> {
                        val bytes = drainBody(input, contentLength)
                        sendJson(output, JSONObject().put("bytes", bytes))
                    }
                    else -> sendError(output, 404, "Not Found")
                }
                output.flush()
            } catch (_: Exception) {
                // 客户端中途断开属正常情况
            }
        }
    }

    /** 读取以 \r\n 或 \n 结尾的一行 ASCII 文本，限制长度防滥用 */
    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.isEmpty()) null else out.toString()
            }
            if (b == '\n'.code) {
                if (out.isNotEmpty() && out[out.length - 1] == '\r') out.deleteCharAt(out.length - 1)
                return out.toString()
            }
            out.append(b.toChar())
            if (out.length > 8192) return null
        }
    }

    private fun param(query: String, key: String): String? {
        return query.split('&')
            .firstOrNull { it.startsWith(key + "=") }
            ?.substringAfter('=')
            ?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }
    }

    private fun headers(out: BufferedOutputStream, status: Int, contentType: String, length: Long) {
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            else -> "Not Found"
        }
        val text = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: $length\r\n" +
            "Cache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type\r\n" +
            "Connection: close\r\n\r\n"
        out.write(text.toByteArray(Charsets.ISO_8859_1))
    }

    private fun sendNoContent(out: BufferedOutputStream) {
        headers(out, 204, "text/plain", 0)
    }

    private fun sendJson(out: BufferedOutputStream, obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        headers(out, 200, "application/json; charset=utf-8", body.size.toLong())
        out.write(body)
    }

    private fun sendDownload(out: BufferedOutputStream, size: Int) {
        headers(out, 200, "application/octet-stream", size.toLong())
        // 填非零字节，避免链路层对全零块做优化导致测速偏低
        val block = ByteArray(8192) { ((it * 31 + 17) and 0xff).toByte() }
        var left = size
        while (left > 0 && running.get()) {
            val n = min(left, block.size)
            out.write(block, 0, n)
            left -= n
        }
    }

    private fun drainBody(input: BufferedInputStream, contentLength: Int): Long {
        val buf = ByteArray(8192)
        var total = 0L
        if (contentLength > 0) {
            var left = contentLength
            while (left > 0) {
                val n = input.read(buf, 0, min(left, buf.size))
                if (n < 0) break
                total += n
                left -= n
            }
        } else {
            // 无 Content-Length 且无 Transfer-Encoding 时视为空体，避免阻塞到超时
            return 0L
        }
        return total
    }

    private fun sendError(out: BufferedOutputStream, status: Int, msg: String) {
        val body = msg.toByteArray(Charsets.UTF_8)
        headers(out, status, "text/plain; charset=utf-8", body.size.toLong())
        out.write(body)
    }
}
