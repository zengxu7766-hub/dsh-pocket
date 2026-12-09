package com.dshpocket.agent.service

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * 无障碍桥：只监听 127.0.0.1 的极简 HTTP/1.1 服务，把容器里的请求翻译成
 * AccessibilityService 的语义 UI 操作（读控件树、点击、滑动、输入）。
 *
 * 与设备 Shell 桥（3090，Shizuku）**完全独立**：本服务由 AccessibilityService 持有，
 * 只要用户在系统无障碍里开启本 App 的服务就能用，不依赖 Shizuku / root / Shell。
 *
 * 约定（所有接口都要 Bearer token）：
 *   GET  /health           → {"ok":true,"enabled":bool}
 *   GET  /window           → {"package":"...","activity":"..."}
 *   GET  /nodes?filter=..  → {"nodes":[{text,desc,className,bounds,clickable,...}]}
 *   POST /action           → {"action":"click|long|focus|scroll|settext","text|desc|bounds|value":...}
 *   POST /gesture          → {"type":"swipe|click","points":[[x,y],...],"durationMs":..}
 *   POST /launch           → {"package":"...","url":"..."}
 *   POST /back             → 触发全局返回
 *   POST /home             → 触发全局 Home
 * 状态码：200 成功 / 400 请求不合法 / 401 未认证 / 404 服务未连接 /
 *         413 body 过大 / 431 头部过大 / 501 不支持的传输 / 500 执行失败。
 */
class A11yBridgeServer(
    private val port: Int,
    private val tokenProvider: () -> String,
    /** 由 AccessibilityService 实现；返回 null 表示成功，否则是错误原因。 */
    private val dispatch: (path: String, action: String, payload: JSONObject) -> DispatchResult,
    private val onAudit: (String) -> Unit = {},
) {
    data class DispatchResult(val ok: Boolean, val data: JSONObject? = null, val error: String? = null)

    @Volatile
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    private fun newWorkerPool() = ThreadPoolExecutor(
        2, 8, 30, TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        { Thread(it, "a11y-bridge").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private var workers = newWorkerPool()

    val isRunning: Boolean get() = running.get()
    val listeningPort: Int get() = serverSocket?.localPort ?: port

    fun start() {
        if (running.getAndSet(true)) return
        workers = newWorkerPool()
        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", port), 8)
            serverSocket = socket
        } catch (e: Exception) {
            running.set(false)
            throw e
        }
        Thread({
            while (running.get()) {
                val client = try {
                    serverSocket?.accept() ?: break
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    Thread.sleep(50)
                    continue
                }
                try {
                    workers.execute { runCatching { handle(client) } }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }, "a11y-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        workers.shutdownNow()
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 5_000
            val input = client.getInputStream()
            val requestLine = try { readLine(input) ?: return } catch (_: TooLong) {
                return respond(client, 431, """{"error":"request line too long"}""")
            }
            val parts = requestLine.split(' ')
            if (parts.size < 2) return respond(client, 400, """{"error":"bad request"}""")
            val method = parts[0].uppercase()
            val target = parts[1]
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")

            val headers = LinkedHashMap<String, String>()
            var headerBytes = 0
            while (true) {
                val line = try { readLine(input) ?: break } catch (_: TooLong) {
                    return respond(client, 431, """{"error":"header too long"}""")
                }
                if (line.isEmpty()) break
                headerBytes += line.length + 2
                if (headers.size > 64 || headerBytes > 16_384) return respond(client, 431, """{"error":"headers too large"}""")
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }

            // 认证优先
            val auth = headers["authorization"].orEmpty()
            val provided = if (auth.length > 7 && auth.substring(0, 7).equals("Bearer ", true)) auth.substring(7).trim() else ""
            val token = runCatching { tokenProvider() }.getOrDefault("")
            if (token.isBlank() || provided != token) return respond(client, 401, """{"error":"unauthorized"}""")
            if (headers["transfer-encoding"] != null) return respond(client, 501, """{"error":"chunked not supported"}""")
            if (headers["expect"]?.contains("100-continue", true) == true) {
                runCatching {
                    val o = client.getOutputStream(); o.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); o.flush()
                }
            }

            val payload = if (method == "POST") {
                val len = headers["content-length"]?.toIntOrNull() ?: return respond(client, 411, """{"error":"content-length required"}""")
                if (len < 0 || len > 262_144) return respond(client, 413, """{"error":"body too large"}""")
                client.soTimeout = 20_000
                String(readExactly(input, len), Charsets.UTF_8)
            } else ""

            val json = runCatching { if (payload.isBlank()) JSONObject() else JSONObject(payload) }.getOrDefault(JSONObject())
            if (query.isNotBlank()) {
                query.split('&').forEach { kv ->
                    val k = kv.substringBefore('='); val v = kv.substringAfter('=', "")
                    if (k.isNotBlank()) json.put(k, v)
                }
            }

            // 审计：只记动作名，不记屏幕文本（隐私：屏幕内容不落盘）
            onAudit("$method $path ${json.optString("action", "")}")

            val result = try {
                dispatch(path, method, json)
            } catch (e: Exception) {
                DispatchResult(false, error = e.message ?: e::class.java.simpleName)
            }
            if (!result.ok) {
                respond(client, 500, JSONObject().put("error", result.error ?: "failed").toString())
            } else {
                respond(client, 200, (result.data ?: JSONObject().put("ok", true)).toString())
            }
        }
    }

    private class TooLong : Exception()

    private fun readLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            total++
            if (total > 16_384) throw TooLong()
        }
        return out.toString("UTF-8")
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length)
        val buf = ByteArray(4096)
        var read = 0
        while (read < length) {
            val n = input.read(buf, 0, minOf(buf.size, length - read))
            if (n <= 0) break
            out.write(buf, 0, n)
            read += n
        }
        return out.toByteArray()
    }

    private fun respond(client: Socket, code: Int, body: String) {
        val reason = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
            404 -> "Not Found"; 411 -> "Length Required"; 413 -> "Payload Too Large"
            431 -> "Header Too Large"; 500 -> "Internal Error"; 501 -> "Not Implemented"
            else -> "Error"
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        runCatching {
            val out = client.getOutputStream()
            out.write("HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(bytes)
            out.flush()
        }
    }

    companion object {
        const val DEFAULT_PORT = 3091
    }
}
