package com.dbvcam.dualcamera

import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网 HTTP 流服务器。
 *
 * 端点：
 *   GET /stream.ts  → video/mp2t，持续推流（OBS 媒体源 / ffmpeg / VLC 可直接吃）
 *   GET /           → 一个说明页，方便用手机浏览器自检
 *
 * 每个客户端拥有独立的 [MpegTsMuxer]，因为 TS 的 continuity counter 必须按客户端独立计数。
 */
class HttpStreamServer(private val port: Int) {

    data class Frame(val data: ByteArray, val ptsUs: Long, val keyFrame: Boolean)

    private class Client(val socket: Socket) {
        val queue = LinkedBlockingQueue<Frame>(6)
        val closed = AtomicBoolean(false)
        val muxer = MpegTsMuxer()
    }

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private val running = AtomicBoolean(false)

    @Volatile
    private var codecConfig: ByteArray? = null

    /** 客户端数量变化回调，用于在界面上显示连接状态。 */
    @Volatile
    var onClientCountChanged: ((Int) -> Unit)? = null

    val clientCount: Int get() = clients.size
    val isRunning: Boolean get() = running.get()

    fun start(): Boolean {
        if (running.get()) return true
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
            running.set(true)
            acceptThread = Thread({ acceptLoop(ss) }, "http-accept").apply {
                isDaemon = true
                start()
            }
            true
        } catch (e: Exception) {
            Logs.e("HTTP 服务器启动失败: ${e.message}")
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        for (c in clients) closeClient(c)
        clients.clear()
        notifyCount()
    }

    /** 编码器输出 SPS/PPS 后调用，新接入的客户端需要它来解码。 */
    fun setCodecConfig(data: ByteArray) {
        codecConfig = data
    }

    fun publish(frame: Frame) {
        if (!running.get()) return
        for (c in clients) {
            if (!c.queue.offer(frame)) {
                // 队列满说明该客户端消费不过来，丢最旧的一帧而不是丢新的关键帧
                c.queue.poll()
                c.queue.offer(frame)
            }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                if (running.get()) Logs.e("accept 失败: ${e.message}")
                break
            }
            if (clients.size >= 3) {
                try { socket.close() } catch (_: Exception) {}
                continue
            }
            Thread({ handleConnection(socket) }, "http-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 5000
            val requestLine = readRequestLine(socket.getInputStream()) ?: run {
                socket.close(); return
            }
            val path = requestLine.split(" ").getOrNull(1) ?: "/"

            if (path.startsWith("/stream")) {
                serveStream(socket)
            } else {
                serveIndex(socket)
            }
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun readRequestLine(input: InputStream): String? {
        val buf = ByteArray(4096)
        var len = 0
        while (len < buf.size) {
            val b = input.read()
            if (b == -1) break
            buf[len++] = b.toByte()
            // 读到请求头结束（\r\n\r\n 或 \n\n）就停
            if (len >= 4 &&
                buf[len - 4] == '\r'.code.toByte() && buf[len - 3] == '\n'.code.toByte() &&
                buf[len - 2] == '\r'.code.toByte() && buf[len - 1] == '\n'.code.toByte()) break
            if (len >= 2 &&
                buf[len - 2] == '\n'.code.toByte() && buf[len - 1] == '\n'.code.toByte()) break
        }
        if (len == 0) return null
        val text = String(buf, 0, len, Charsets.UTF_8)
        return text.lineSequence().firstOrNull()?.trim()?.ifEmpty { null }
    }

    private fun serveIndex(socket: Socket) {
        val body = """
            <!doctype html><html><head><meta charset="utf-8">
            <title>手机镜头流</title></head>
            <body style="font-family:sans-serif;padding:24px">
            <h2>手机镜头流服务运行中</h2>
            <p>把下面这个地址填进 OBS 的「媒体源」：</p>
            <p style="font-size:18px"><b>http://${NetworkUtils.localIpAddress()}:$port/stream.ts</b></p>
            <p>当前客户端数：${clients.size}</p>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
        val out = BufferedOutputStream(socket.getOutputStream(), 4096)
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
        try { socket.close() } catch (_: Exception) {}
    }

    private fun serveStream(socket: Socket) {
        val client = Client(socket)
        clients.add(client)
        notifyCount()

        val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))

        // 先给客户端 PAT/PMT，再给 SPS/PPS，之后才是实时帧
        out.write(client.muxer.header())
        codecConfig?.let {
            out.write(client.muxer.mux(it, 0L, forceSections = true, isConfig = true))
        }
        out.flush()

        socket.soTimeout = 0
        try {
            while (running.get() && !client.closed.get()) {
                val frame = client.queue.poll(2, TimeUnit.SECONDS) ?: continue
                // 关键帧前补发 SPS/PPS，保证中途接入和断线重连都能立刻解出画面
                if (frame.keyFrame) {
                    val cfg = codecConfig
                    if (cfg != null && cfg.isNotEmpty() && !annexBContainsSps(frame.data)) {
                        out.write(client.muxer.mux(cfg, 0L, isConfig = true))
                    }
                }
                out.write(client.muxer.mux(frame.data, frame.ptsUs))
                out.flush()
            }
        } catch (e: SocketException) {
            // 客户端正常断开
        } catch (e: Exception) {
            Logs.e("推流写入中断: ${e.message}")
        } finally {
            closeClient(client)
        }
    }

    private fun closeClient(client: Client) {
        if (!client.closed.compareAndSet(false, true)) return
        clients.remove(client)
        try { client.socket.close() } catch (_: Exception) {}
        notifyCount()
    }

    private fun notifyCount() {
        onClientCountChanged?.invoke(clients.size)
    }
}

object Logs {
    private const val TAG = "PhoneCam"

    @Volatile
    var verbose = true

    fun d(msg: String) {
        if (verbose) android.util.Log.d(TAG, msg)
    }

    fun e(msg: String) {
        android.util.Log.e(TAG, msg)
    }
}
