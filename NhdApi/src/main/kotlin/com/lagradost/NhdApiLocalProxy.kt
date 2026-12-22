package com.lagradost

import android.util.Base64
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * Local Proxy nâng cấp kết hợp NxshaLocalProxy (repo silentmist3590/noname4) + xử lý đổi đuôi:
 * - Fix ExoPlayer 2003/2004/3003 cho HLS (.m3u8), DASH (.mpd), MP4, TS và file đổi đuôi (.png/.jpg/.webp).
 * - Chuẩn hóa Origin (không dấu '/' cuối), không rò rỉ Cookie sang CDN thứ 3 (như workers.dev).
 * - Tự retry 403 bằng cách bỏ Origin/Referer.
 * - Cắt bỏ header ảnh giả trước #EXTM3U hoặc sync byte MPEG-TS 0x47.
 */
object NhdApiLocalProxy {
    const val PROXY_PORT = 18989
    private val DISGUISED_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "txt", "ico", "woff")

    @Volatile
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newFixedThreadPool(4)

    @Synchronized
    fun ensureStarted() {
        if (serverSocket != null && serverSocket?.isClosed == false) return
        runCatching {
            val socket = ServerSocket(PROXY_PORT, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            executor.submit {
                while (!socket.isClosed) {
                    try {
                        val client = socket.accept()
                        executor.submit { handleClient(client) }
                    } catch (_: Throwable) {
                        if (socket.isClosed) break
                    }
                }
            }
            NhdApiLogger.stage("LOAD_LINK", "NhdApiLocalProxy đang chạy tại 127.0.0.1:$PROXY_PORT")
        }.onFailure {
            NhdApiLogger.stage("ERROR", "Không mở được NhdApiLocalProxy cổng $PROXY_PORT", it)
        }
    }

    fun isDisguisedUrl(url: String): Boolean {
        val clean = url.substringBefore("?").substringBefore("#").lowercase()
        val ext = clean.substringAfterLast(".", "")
        return ext in DISGUISED_EXTS
    }

    fun detectLinkType(url: String): ExtractorLinkType {
        val lower = url.lowercase()
        return when {
            lower.contains(".m3u8") || lower.contains("/m3u8") || lower.contains("playlist") -> ExtractorLinkType.M3U8
            lower.contains(".mpd") -> ExtractorLinkType.DASH
            isDisguisedUrl(url) -> ExtractorLinkType.M3U8
            lower.contains(".mp4") || lower.contains(".mkv") || lower.contains(".webm") -> ExtractorLinkType.VIDEO
            else -> ExtractorLinkType.M3U8
        }
    }

    fun wrapUrl(targetUrl: String, headers: Map<String, String>, forceMime: String = ""): String {
        ensureStarted()
        val normalized = LinkedHashMap<String, String>(headers)
        normalized["Origin"]?.let { normalized["Origin"] = it.trimEnd('/') }
        val hdrText = normalized.entries.joinToString("\n") { "${it.key}:${it.value}" }
        val encodedUrl = URLEncoder.encode(targetUrl, "UTF-8")
        val encodedHdr = Base64.encodeToString(hdrText.toByteArray(StandardCharsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
        val mimeParam = if (forceMime.isNotBlank()) "&m=${URLEncoder.encode(forceMime, "UTF-8")}" else ""
        return "http://127.0.0.1:$PROXY_PORT/stream?u=$encodedUrl&h=$encodedHdr$mimeParam"
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) rangeHeader = line.substringAfter(":").trim()
                }

                val query = parts[1].substringAfter("?", "")
                val params = query.split("&").mapNotNull {
                    val idx = it.indexOf("=")
                    if (idx <= 0) null else it.substring(0, idx) to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                }.toMap()

                val targetUrl = params["u"] ?: return writeSimple(s.getOutputStream(), 400, "Missing u")
                val forceMime = params["m"].orEmpty()
                val headerMap = LinkedHashMap<String, String>()
                params["h"]?.let { encoded ->
                    String(Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP), StandardCharsets.UTF_8)
                        .lines().forEach { line ->
                            val idx = line.indexOf(":")
                            if (idx > 0) headerMap[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                        }
                }

                // Không rò rỉ Cookie của site gốc sang CDN bên thứ 3
                val targetHost = runCatching { URI(targetUrl).host?.lowercase() }.getOrNull().orEmpty()
                val refHost = headerMap["Referer"]?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }.orEmpty()
                if (targetHost.isNotBlank() && refHost.isNotBlank() && targetHost != refHost && !targetHost.endsWith(".$refHost")) {
                    headerMap.remove("Cookie")
                }

                // Retry tự động khi gặp 403 (bỏ Origin / Referer như NxshaLocalProxy)
                val attempts = listOf(
                    headerMap,
                    headerMap.filterKeys { !it.equals("Origin", true) },
                    headerMap.filterKeys { !it.equals("Origin", true) && !it.equals("Referer", true) }
                )

                var done = false
                for (attemptHeaders in attempts) {
                    val rb = Request.Builder().url(targetUrl).get()
                    attemptHeaders.forEach { (k, v) -> rb.header(k, v) }
                    if (!rangeHeader.isNullOrBlank()) rb.header("Range", rangeHeader)

                    CloudflareHelper.safeClient.newCall(rb.build()).execute().use { resp ->
                        if (resp.code == 403 && attemptHeaders !== attempts.last()) {
                            return@use
                        }
                        val body = resp.body ?: return writeSimple(s.getOutputStream(), 502, "Empty upstream")
                        val cleanBytes = stripFakeImageHeader(body.bytes())
                        val isPlaylist = looksLikeM3u8(cleanBytes) || forceMime.contains("mpegurl")
                        val isDash = looksLikeDash(cleanBytes) || forceMime.contains("dash")
                        val out = s.getOutputStream()

                        when {
                            isPlaylist -> {
                                val rewritten = rewriteM3u8Segments(
                                    String(cleanBytes, StandardCharsets.UTF_8), targetUrl, attemptHeaders
                                ).toByteArray(StandardCharsets.UTF_8)
                                writeBinary(out, resp.code, "application/vnd.apple.mpegurl", rewritten, null)
                            }
                            isDash -> {
                                writeBinary(out, resp.code, "application/dash+xml", cleanBytes, resp.header("Content-Range"))
                            }
                            else -> {
                                val mime = when {
                                    forceMime.isNotBlank() -> forceMime
                                    looksLikeTsSegment(cleanBytes) -> "video/mp2t"
                                    targetUrl.lowercase().contains(".mp4") -> "video/mp4"
                                    else -> resp.header("Content-Type")?.takeUnless { it.startsWith("image/") || it.startsWith("text/") }
                                        ?: "video/mp2t"
                                }
                                writeBinary(out, resp.code, mime, cleanBytes, resp.header("Content-Range"))
                            }
                        }
                        done = true
                    }
                    if (done) break
                }
            } catch (e: Throwable) {
                NhdApiLogger.stage("ERROR", "Proxy request lỗi", e)
            }
        }
    }

    fun stripFakeImageHeader(bytes: ByteArray): ByteArray {
        if (bytes.size < 16) return bytes
        val maxScan = minOf(bytes.size, 4096)
        val extm3u = "#EXTM3U".toByteArray(StandardCharsets.US_ASCII)
        for (i in 0..maxScan - extm3u.size) {
            var match = true
            for (j in extm3u.indices) {
                if (bytes[i + j] != extm3u[j]) { match = false; break }
            }
            if (match && i > 0) return bytes.copyOfRange(i, bytes.size)
            if (match) return bytes
        }
        val isPng = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()
        val isGif = bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte()
        val isJpg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        if (isPng || isGif || isJpg) {
            for (i in 0 until minOf(bytes.size - 376, 8192)) {
                if (bytes[i] == 0x47.toByte() && bytes[i + 188] == 0x47.toByte() && bytes[i + 376] == 0x47.toByte()) {
                    return bytes.copyOfRange(i, bytes.size)
                }
            }
        }
        return bytes
    }

    private fun looksLikeM3u8(bytes: ByteArray): Boolean =
        bytes.size >= 7 && String(bytes.copyOfRange(0, minOf(bytes.size, 64)), StandardCharsets.UTF_8).trimStart().startsWith("#EXTM3U")

    private fun looksLikeDash(bytes: ByteArray): Boolean =
        bytes.size >= 16 && String(bytes.copyOfRange(0, minOf(bytes.size, 128)), StandardCharsets.UTF_8).contains("<MPD", ignoreCase = true)

    private fun looksLikeTsSegment(bytes: ByteArray): Boolean =
        bytes.size > 376 && bytes[0] == 0x47.toByte() && bytes[188] == 0x47.toByte() && bytes[376] == 0x47.toByte()

    private fun rewriteM3u8Segments(playlist: String, playlistUrl: String, headers: Map<String, String>): String {
        val baseUri = runCatching { URI(playlistUrl) }.getOrNull()
        return playlist.lines().joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) {
                if (t.contains("URI=\"")) {
                    Regex("URI=\"([^\"]+)\"").replace(t) { m ->
                        val abs = resolveUrl(baseUri, m.groupValues[1])
                        "URI=\"${wrapUrl(abs, headers)}\""
                    }
                } else line
            } else {
                val abs = resolveUrl(baseUri, t)
                wrapUrl(abs, headers, if (isDisguisedUrl(abs)) "video/mp2t" else "")
            }
        }
    }

    private fun resolveUrl(baseUri: URI?, ref: String): String =
        if (ref.startsWith("http://") || ref.startsWith("https://")) ref
        else runCatching { baseUri?.resolve(ref)?.toString() ?: ref }.getOrDefault(ref)

    private fun writeSimple(out: OutputStream, status: Int, msg: String) =
        writeBinary(out, status, "text/plain; charset=utf-8", msg.toByteArray(StandardCharsets.UTF_8), null)

    private fun writeBinary(out: OutputStream, status: Int, mime: String, data: ByteArray, contentRange: String?) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status OK\r\n")
        sb.append("Content-Type: $mime\r\n")
        sb.append("Content-Length: ${data.size}\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        if (!contentRange.isNullOrBlank()) sb.append("Content-Range: $contentRange\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        out.write(data)
        out.flush()
    }
}
