package com.vrock

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * HTTP server nhỏ trên 127.0.0.1 để phục vụ phụ đề đã giải nén cho player.
 * Tránh việc player phải đọc file nén .gz/.zip (gây crash).
 */
object LocalSubServer {
    private var server: ServerSocket? = null
    @Volatile private var port: Int = 0
    private val store = ConcurrentHashMap<String, ByteArray>()

    @Synchronized
    fun ensureStarted(): Int {
        if (server != null && port > 0) return port
        try {
            server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            port = server!!.localPort
            Thread({
                while (server?.isClosed == false) {
                    try {
                        val s = server!!.accept()
                        Thread { handle(s) }.apply { isDaemon = true }.start()
                    } catch (_: Exception) {
                        if (server?.isClosed == true) break
                    }
                }
            }, "Vrock-SubServer").apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            ClipboardLogger.logAndCopy("SUBSRV", "✗ Start fail: ${t.message}")
        }
        return port
    }

    fun publish(name: String, bytes: ByteArray): String? {
        val p = ensureStarted()
        if (p <= 0) return null
        store[name] = bytes
        return "http://127.0.0.1:$p/$name"
    }

    private fun handle(socket: Socket) {
        try {
            socket.use {
                val reader = socket.getInputStream().bufferedReader()
                val reqLine = reader.readLine() ?: return
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                }
                val path = reqLine.split(" ").getOrNull(1)
                    ?.trimStart('/')?.substringBefore('?') ?: return
                val data = store[path]
                val out = socket.getOutputStream()
                if (data == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                } else {
                    val ct = when {
                        path.endsWith(".vtt") -> "text/vtt"
                        path.endsWith(".ass") || path.endsWith(".ssa") -> "text/plain"
                        else -> "text/plain"
                    }
                    out.write("HTTP/1.1 200 OK\r\n".toByteArray())
                    out.write("Content-Type: $ct; charset=utf-8\r\n".toByteArray())
                    out.write("Content-Length: ${data.size}\r\n".toByteArray())
                    out.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
                    out.write("Connection: close\r\n\r\n".toByteArray())
                    out.write(data)
                }
                out.flush()
            }
        } catch (_: Throwable) {}
    }
}
