package com.lagradost

import com.lagradost.cloudstream3.app
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object OhPhimProxy {
    private val started = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "ohphim-hls-proxy").apply { isDaemon = true }
    }
    private val headerStore = ConcurrentHashMap<String, Map<String, String>>()
    private val token = UUID.randomUUID().toString().replace("-", "").take(12)

    @Volatile
    private var port: Int = 0

    @Synchronized
    private fun ensureStarted(): Int {
        if (started.get() && port > 0) return port
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        port = server.localPort
        started.set(true)
        pool.execute {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: continue
                pool.execute { handle(sock) }
            }
        }
        return port
    }

    fun wrap(url: String, headers: Map<String, String>): String {
        val p = ensureStarted()
        val key = UUID.randomUUID().toString().replace("-", "").take(10)
        if (headerStore.size > 32) headerStore.clear()
        headerStore[key] = LinkedHashMap(headers)
        return "http://127.0.0.1:$p/$token/m3u8?k=$key&u=${URLEncoder.encode(url, "UTF-8")}"
    }

    private fun localUrl(p: Int, key: String, target: String, isM3u8: Boolean): String {
        val kind = if (isM3u8) "m3u8" else "seg"
        return "http://127.0.0.1:$p/$token/$kind?k=$key&u=${URLEncoder.encode(target, "UTF-8")}"
    }

    private fun resolveUrl(baseUrl: String, ref: String): String =
        runCatching { URI(baseUrl).resolve(ref.trim()).toString() }.getOrDefault(ref.trim())

    private fun rewritePlaylist(body: String, baseUrl: String, p: Int, key: String): String {
        val uriAttrRx = Regex("""URI="([^"]+)"""")
        return body.lineSequence().joinToString("\n") { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> raw
                line.startsWith("#") -> uriAttrRx.replace(raw) { m ->
                    val abs = resolveUrl(baseUrl, m.groupValues[1])
                    val isPl = abs.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                    """URI="${localUrl(p, key, abs, isPl)}""""
                }
                else -> {
                    val abs = resolveUrl(baseUrl, line)
                    val isPl = abs.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                    localUrl(p, key, abs, isPl)
                }
            }
        }
    }

    private fun readUpTo(input: InputStream, maxBytes: Int): ByteArray {
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
        }
        return if (total == buf.size) buf else buf.copyOf(total)
    }

    private fun isImageDisguised(head: ByteArray, url: String): Boolean {
        val path = url.substringBefore('?').lowercase(Locale.ROOT)
        if (path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
            path.endsWith(".gif") || path.endsWith(".webp")
        ) return true
        return head.size >= 8 &&
            head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
            head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()
    }

    private fun findMpegTsOffset(buf: ByteArray): Int {
        val sync = 0x47.toByte()
        val limit = buf.size - 376
        if (limit <= 0) return -1
        for (i in 0 until limit) {
            if (buf[i] == sync && buf[i + 188] == sync && buf[i + 376] == sync) {
                return i
            }
        }
        return -1
    }

    private fun parseQuery(qs: String): Map<String, String> {
        val out = HashMap<String, String>()
        if (qs.isBlank()) return out
        for (pair in qs.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                out[pair.substring(0, idx)] = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return out
    }

    private fun readHeaderBlock(input: BufferedInputStream): List<String> {
        val lines = ArrayList<String>()
        val buf = ByteArrayOutputStream()
        while (lines.size < 64) {
            buf.reset()
            while (true) {
                val b = input.read()
                if (b == -1) return lines
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
                if (buf.size() > 8192) return lines
            }
            val line = buf.toString("ISO-8859-1")
            if (line.isEmpty()) break
            lines.add(line)
        }
        return lines
    }

    private fun sendStatus(out: BufferedOutputStream, code: Int, text: String) {
        val msg = "HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(msg.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream(), 16 * 1024)
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            val lines = readHeaderBlock(input)
            if (lines.isEmpty()) return

            val parts = lines[0].split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            if (method != "GET" && method != "HEAD") {
                sendStatus(out, 405, "Method Not Allowed")
                return
            }

            val fullPath = parts[1]
            val path = fullPath.substringBefore('?')
            val query = parseQuery(fullPath.substringAfter('?', ""))
            if (!path.startsWith("/$token/")) {
                sendStatus(out, 403, "Forbidden")
                return
            }
            val isPlaylistReq = path.endsWith("/m3u8")
            val key = query["k"].orEmpty()
            val targetUrl = query["u"].orEmpty()
            val hdrs = headerStore[key]
            if (!targetUrl.startsWith("http", true) || hdrs == null) {
                sendStatus(out, 404, "Not Found")
                return
            }

            var reqRange = ""
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx <= 0) continue
                val k = lines[i].substring(0, idx).trim()
                val v = lines[i].substring(idx + 1).trim()
                if (k.equals("Range", true)) reqRange = v
            }

            val reqB = Request.Builder().url(targetUrl)
            if (method == "HEAD") reqB.head() else reqB.get()
            hdrs.forEach { (k, v) ->
                if (!k.equals("Accept-Encoding", true) && !k.equals("Host", true)) {
                    reqB.header(k, v)
                }
            }
            if (!isPlaylistReq) reqB.header("Accept-Encoding", "identity")
            if (reqRange.isNotBlank() && !targetUrl.substringBefore('?').endsWith(".png", true)) {
                reqB.header("Range", reqRange)
            }

            runCatching {
                app.baseClient.newCall(reqB.build()).execute().use { resp ->
                    if (isPlaylistReq && resp.isSuccessful && method == "GET") {
                        val finalUrl = resp.request.url.toString()
                        val rawText = resp.body?.string().orEmpty()
                        val rewritten = rewritePlaylist(rawText, finalUrl, port, key)
                        val bytes = rewritten.toByteArray(Charsets.UTF_8)
                        val head = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Cache-Control: no-store\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(head.toByteArray(Charsets.ISO_8859_1))
                        out.write(bytes)
                        out.flush()
                        return@use
                    }

                    if (method == "HEAD" || !resp.isSuccessful) {
                        val msg = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                        out.write(msg.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                        return@use
                    }

                    val bodyStream = resp.body?.byteStream() ?: return@use
                    bodyStream.use { bs ->
                        val headBuf = readUpTo(bs, 4096)
                        val disguised = isImageDisguised(headBuf, targetUrl)
                        val tsOffset = if (disguised) findMpegTsOffset(headBuf) else 0
                        val startOffset = if (tsOffset > 0) tsOffset else 0

                        val origLen = resp.header("Content-Length")?.toLongOrNull()
                        val finalLen = if (origLen != null && startOffset > 0) origLen - startOffset else origLen
                        val ct = if (disguised && tsOffset >= 0) {
                            "video/MP2T"
                        } else {
                            resp.header("Content-Type") ?: "application/octet-stream"
                        }

                        val sb = StringBuilder()
                        sb.append("HTTP/1.1 ").append(resp.code).append(' ').append(resp.message.ifBlank { "OK" }).append("\r\n")
                        sb.append("Content-Type: ").append(ct).append("\r\n")
                        if (finalLen != null && finalLen >= 0) {
                            sb.append("Content-Length: ").append(finalLen).append("\r\n")
                        }
                        resp.header("Content-Range")?.takeIf { startOffset == 0 }?.let {
                            sb.append("Content-Range: ").append(it).append("\r\n")
                        }
                        sb.append("Cache-Control: no-store\r\n")
                        sb.append("Connection: close\r\n\r\n")
                        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))

                        if (headBuf.size > startOffset) {
                            out.write(headBuf, startOffset, headBuf.size - startOffset)
                        }
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = bs.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                }
            }
        }
    }
}
