package com.lagradost

import android.webkit.CookieManager
import com.lagradost.cloudstream3.app
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Proxy HTTP cục bộ trên 127.0.0.1 dùng OkHttp HTTP/2.
 * Khắc phục lỗi ExoPlayer 2004 (ERROR_CODE_IO_BAD_HTTP_STATUS) cho cả DASH (.mpd) và HLS (.m3u8):
 *  - Chuẩn hóa header Origin (không dấu '/' cuối) và Referer theo site gốc.
 *  - Không rò rỉ Cookie của nxsha.space sang CDN bên thứ 3 (như workers.dev).
 *  - Tự retry khi gặp 403 (bỏ Origin / Referer) hoặc lỗi tạm thời 429/5xx.
 *  - Ánh xạ SegmentTemplate của DASH theo path để không làm hỏng placeholder $RepresentationID$ / $Number%05d$.
 */
object NxshaLocalProxy {
    private const val TAG = "Proxy"
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private sealed class Entry {
        class InlineText(val body: ByteArray, val contentType: String) : Entry()
        class RemotePlaylist(val url: String, val headers: Map<String, String>) : Entry()
        class RemoteResource(val url: String, val headers: Map<String, String>, val fallbackMime: String) : Entry()
        class DashTemplate(
            val mediaTemplate: String,
            val headers: Map<String, String>,
            val placeholder: String
        ) : Entry()
    }

    private val seq = AtomicLong(0)
    private val pool = Executors.newCachedThreadPool()
    private val entries = Collections.synchronizedMap(
        object : LinkedHashMap<String, Entry>(2048, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
                size > 40_000
        }
    )

    private var server: ServerSocket? = null
    private var listenPort: Int = -1

    @Volatile
    private var cachedClient: OkHttpClient? = null

    private fun client(): OkHttpClient {
        cachedClient?.let { return it }
        return synchronized(this) {
            cachedClient ?: app.baseClient.newBuilder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
                .also { cachedClient = it }
        }
    }

    @Synchronized
    fun ensureStarted(): Int {
        val current = server
        if (current != null && !current.isClosed && listenPort > 0) return listenPort
        return try {
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            server = ss
            listenPort = ss.localPort
            Thread {
                while (!ss.isClosed) {
                    val clientSock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute { handle(clientSock) }
                }
            }.apply { isDaemon = true }.start()
            listenPort
        } catch (e: Exception) {
            NxshaLogger.w(TAG, "Không khởi động được LocalProxy: ${e.message}")
            -1
        }
    }

    fun originOf(url: String): String =
        Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.getOrNull(1).orEmpty()

    fun resolveUrl(base: String, ref: String): String {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) return trimmed
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        if (trimmed.startsWith("//")) {
            val scheme = if (base.startsWith("http://", ignoreCase = true)) "http:" else "https:"
            return scheme + trimmed
        }
        return runCatching {
            URI(base).resolve(trimmed).toString()
        }.getOrElse {
            val origin = originOf(base)
            if (trimmed.startsWith("/") && origin.isNotEmpty()) origin + trimmed
            else base.substringBefore('#').substringBefore('?').substringBeforeLast('/') + "/" + trimmed
        }
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")

    fun sanitizeHeadersForUrl(url: String, custom: Map<String, String>, ua: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        custom.forEach { (k, v) ->
            val key = k.trim()
            val valStr = v.trim()
            if (key.isNotEmpty() && valStr.isNotEmpty()) {
                when {
                    key.equals("Origin", true) -> out["Origin"] = valStr.trimEnd('/')
                    key.equals("Referer", true) -> out["Referer"] = valStr
                    key.equals("User-Agent", true) -> out["User-Agent"] = valStr
                    key.equals("Cookie", true) -> {
                        val targetHost = hostOf(url)
                        val siteHost = hostOf(NxshaConfig.SITE)
                        if (targetHost.isNotEmpty() && siteHost.isNotEmpty() && targetHost.endsWith(siteHost)) {
                            out["Cookie"] = valStr
                        }
                    }
                    else -> out[key] = valStr
                }
            }
        }
        if (!out.containsKey("User-Agent")) {
            out["User-Agent"] = ua.ifBlank { DEFAULT_UA }
        }
        if (!out.containsKey("Referer")) {
            out["Referer"] = NxshaConfig.SITE + "/"
        }
        if (!out.containsKey("Origin")) {
            out["Origin"] = NxshaConfig.SITE.trimEnd('/')
        }
        // Chỉ đính kèm cookie WebView nếu URL thuộc domain nxsha.space
        val targetHost = hostOf(url)
        val siteHost = hostOf(NxshaConfig.SITE)
        if (!out.containsKey("Cookie") && targetHost.isNotEmpty() && siteHost.isNotEmpty() && targetHost.endsWith(siteHost)) {
            val ck = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            if (!ck.isNullOrBlank()) out["Cookie"] = ck
        }
        return out
    }

    /**
     * Xây dựng các bộ header fallback để tránh HTTP 403 do khác biệt Origin/Referer giữa các CDN.
     */
    private fun headerVariants(base: Map<String, String>): List<Map<String, String>> {
        val v1 = LinkedHashMap(base)
        val v2 = LinkedHashMap(base).apply { remove("Origin") }
        val v3 = LinkedHashMap(base).apply {
            remove("Origin")
            remove("Referer")
        }
        return listOf(v1, v2, v3).distinct()
    }

    fun fetchText(url: String, customHeaders: Map<String, String>, ua: String): Pair<String, String>? {
        val sanitized = sanitizeHeadersForUrl(url, customHeaders, ua)
        val variants = headerVariants(sanitized)
        for (attempt in 0..2) {
            val hdr = variants.getOrElse(attempt) { variants.last() }
            val req = Request.Builder()
                .url(url)
                .apply {
                    hdr.forEach { (k, v) -> header(k, v) }
                    if (!hdr.containsKey("Accept")) header("Accept", "*/*")
                }
                .build()
            try {
                client().newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val finalUrl = resp.request.url.toString()
                        val body = resp.body?.string().orEmpty()
                        return finalUrl to body
                    }
                    if (resp.code == 403 && attempt < variants.lastIndex) {
                        continue
                    }
                    if (resp.code == 429 || resp.code in 500..599) {
                        Thread.sleep(250L * (attempt + 1))
                        continue
                    }
                    NxshaLogger.w(TAG, "fetchText HTTP ${resp.code}: ${url.take(120)}")
                    return null
                }
            } catch (e: Exception) {
                if (attempt == 2) {
                    NxshaLogger.w(TAG, "fetchText lỗi: ${e.message}")
                    return null
                }
                runCatching { Thread.sleep(250L * (attempt + 1)) }
            }
        }
        return null
    }

    fun registerInlinePlaylist(text: String): String {
        val port = ensureStarted()
        if (port <= 0) return ""
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = Entry.InlineText(text.toByteArray(Charsets.UTF_8), "application/vnd.apple.mpegurl")
        return "http://127.0.0.1:$port/$id"
    }

    fun registerPlaylist(rawText: String, baseUrl: String, customHeaders: Map<String, String>, ua: String): String {
        val port = ensureStarted()
        if (port <= 0) return baseUrl
        val hdr = sanitizeHeadersForUrl(baseUrl, customHeaders, ua)
        val rewritten = rewriteHlsPlaylist(rawText, baseUrl, hdr, port)
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = Entry.InlineText(rewritten.toByteArray(Charsets.UTF_8), "application/vnd.apple.mpegurl")
        return "http://127.0.0.1:$port/$id"
    }

    fun registerRemotePlaylist(url: String, customHeaders: Map<String, String>, ua: String): String {
        val port = ensureStarted()
        if (port <= 0) return url
        val hdr = sanitizeHeadersForUrl(url, customHeaders, ua)
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = Entry.RemotePlaylist(url, hdr)
        return "http://127.0.0.1:$port/$id"
    }

    fun registerSubtitle(url: String, customHeaders: Map<String, String>, ua: String): String {
        val port = ensureStarted()
        if (port <= 0) return url
        val hdr = sanitizeHeadersForUrl(url, customHeaders, ua)
        val (mime, ext) = detectSegMimeAndExt(url).let { (m, e) ->
            if (e == "vtt" || e == "srt") m to e else "text/vtt; charset=utf-8" to "vtt"
        }
        return registerResource(url, hdr, ext, mime, port)
    }

    private fun registerResource(url: String, hdr: Map<String, String>, ext: String, mime: String, port: Int): String {
        val id = "seg_${seq.incrementAndGet()}.$ext"
        entries[id] = Entry.RemoteResource(url, hdr, mime)
        return "http://127.0.0.1:$port/$id"
    }

    private fun detectSegMimeAndExt(url: String): Pair<String, String> {
        val clean = url.substringBefore('#').substringBefore('?').lowercase()
        val fileName = clean.substringAfterLast('/')
        return when {
            fileName.contains(".m4s") || fileName.contains(".mp4") -> "video/mp4" to "m4s"
            fileName.contains(".aac") -> "audio/aac" to "aac"
            fileName.contains(".vtt") -> "text/vtt; charset=utf-8" to "vtt"
            fileName.contains(".srt") -> "application/x-subrip; charset=utf-8" to "srt"
            fileName.contains(".key") -> "application/octet-stream" to "key"
            else -> "video/mp2t" to "ts"
        }
    }

    fun rewriteHlsUriLine(line: String, baseUrl: String, hdr: Map<String, String>, port: Int): String {
        val uriRegex = Regex("""URI="([^"]+)"""")
        return uriRegex.replace(line) { mr ->
            val abs = resolveUrl(baseUrl, mr.groupValues[1])
            val lower = abs.substringBefore('#').substringBefore('?').lowercase()
            val proxied = when {
                line.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    line.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) ||
                    lower.endsWith(".m3u8") -> {
                    val id = "pl_${seq.incrementAndGet()}.m3u8"
                    entries[id] = Entry.RemotePlaylist(abs, hdr)
                    "http://127.0.0.1:$port/$id"
                }
                line.startsWith("#EXT-X-MAP", ignoreCase = true) ->
                    registerResource(abs, hdr, "mp4", "video/mp4", port)
                line.startsWith("#EXT-X-KEY", ignoreCase = true) ->
                    registerResource(abs, hdr, "key", "application/octet-stream", port)
                else -> {
                    val (mime, ext) = detectSegMimeAndExt(abs)
                    registerResource(abs, hdr, ext, mime, port)
                }
            }
            """URI="$proxied""""
        }
    }

    private fun rewriteHlsPlaylist(raw: String, baseUrl: String, hdr: Map<String, String>, port: Int): String {
        val lines = raw.trimStart('\uFEFF').replace("\r\n", "\n").lines()
        val out = StringBuilder(raw.length + 512)
        var nextIsVariant = false
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> out.append('\n')
                trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) -> {
                    if (trimmed.contains("URI=\"")) {
                        out.append(rewriteHlsUriLine(trimmed, baseUrl, hdr, port)).append('\n')
                    } else {
                        nextIsVariant = true
                        out.append(trimmed).append('\n')
                    }
                }
                trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    out.append(rewriteHlsUriLine(trimmed, baseUrl, hdr, port)).append('\n')
                }
                trimmed.startsWith("#") -> out.append(trimmed).append('\n')
                else -> {
                    val abs = resolveUrl(baseUrl, trimmed)
                    val clean = abs.substringBefore('#').substringBefore('?').lowercase()
                    val proxied = if (nextIsVariant || clean.endsWith(".m3u8")) {
                        nextIsVariant = false
                        val id = "pl_${seq.incrementAndGet()}.m3u8"
                        entries[id] = Entry.RemotePlaylist(abs, hdr)
                        "http://127.0.0.1:$port/$id"
                    } else {
                        val (mime, ext) = detectSegMimeAndExt(abs)
                        registerResource(abs, hdr, ext, mime, port)
                    }
                    out.append(proxied).append('\n')
                }
            }
        }
        return out.toString()
    }

    private fun xmlUnescape(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    /**
     * Rewrite DASH MPD qua proxy cục bộ.
     * Mọi thuộc tính initialization / media / BaseURL đều được ánh xạ sang 127.0.0.1
     * nhưng vẫn giữ nguyên cú pháp $Number%05d$ / $Number$ / $Time$ để ExoPlayer tự thay thế.
     */
    fun registerDashManifest(
        rawMpd: String,
        mpdBaseUrl: String,
        customHeaders: Map<String, String>,
        ua: String
    ): String {
        val port = ensureStarted()
        if (port <= 0) return mpdBaseUrl
        val hdr = sanitizeHeadersForUrl(mpdBaseUrl, customHeaders, ua)

        // Xử lý từng khối <Representation ...> ... </Representation> để thay đúng $RepresentationID$
        val repBlockRegex = Regex("""(<Representation\b[^>]*\bid="([^"]+)"[^>]*>)(.*?)(</Representation>)""", RegexOption.DOT_MATCHES_ALL)
        val initAttrRegex = Regex("""initialization="([^"]+)"""")
        val mediaAttrRegex = Regex("""media="([^"]+)"""")
        val baseUrlTagRegex = Regex("""(<BaseURL[^>]*>)([^<]+)(</BaseURL>)""", RegexOption.IGNORE_CASE)
        val numTokenRegex = Regex("\\\$Number(?:%[^$]*)?\\\$")
        val timeTokenRegex = Regex("\\\$Time(?:%[^$]*)?\\\$")

        var rewritten = repBlockRegex.replace(rawMpd) { rm ->
            val openTag = rm.groupValues[1]
            val repId = rm.groupValues[2]
            var inner = rm.groupValues[3]
            val closeTag = rm.groupValues[4]

            inner = initAttrRegex.replace(inner) { im ->
                val rawInit = xmlUnescape(im.groupValues[1]).replace("\$RepresentationID\$", repId)
                val absInit = resolveUrl(mpdBaseUrl, rawInit)
                val proxied = registerResource(absInit, hdr, "mp4", "video/mp4", port)
                """initialization="${xmlEscape(proxied)}""""
            }

            inner = mediaAttrRegex.replace(inner) { mm ->
                val rawMed = xmlUnescape(mm.groupValues[1]).replace("\$RepresentationID\$", repId)
                val absMed = resolveUrl(mpdBaseUrl, rawMed)
                val numMatch = numTokenRegex.find(absMed)
                val timeMatch = timeTokenRegex.find(absMed)
                val token = numMatch?.value ?: timeMatch?.value
                val proxied = if (token != null) {
                    val key = "dt_${seq.incrementAndGet()}"
                    entries[key] = Entry.DashTemplate(absMed, hdr, token)
                    "http://127.0.0.1:$port/dash/$key/$token.m4s"
                } else {
                    registerResource(absMed, hdr, "m4s", "video/mp4", port)
                }
                """media="${xmlEscape(proxied)}""""
            }

            openTag + inner + closeTag
        }

        // Fallback cho các URL SegmentTemplate nằm ngoài khối Representation hoặc thẻ <BaseURL>
        rewritten = baseUrlTagRegex.replace(rewritten) { bm ->
            val rawU = xmlUnescape(bm.groupValues[2]).trim()
            if (rawU.startsWith("http://127.0.0.1:$port/")) {
                bm.value
            } else {
                val absU = resolveUrl(mpdBaseUrl, rawU)
                val proxied = registerResource(absU, hdr, "mp4", "video/mp4", port)
                bm.groupValues[1] + xmlEscape(proxied) + bm.groupValues[3]
            }
        }

        val id = "mpd_${seq.incrementAndGet()}.mpd"
        entries[id] = Entry.InlineText(rewritten.toByteArray(Charsets.UTF_8), "application/dash+xml; charset=utf-8")
        return "http://127.0.0.1:$port/$id"
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val reqLine = reader.readLine() ?: return
            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("Range", true)) {
                    rangeHeader = line.substring(colon + 1).trim()
                }
            }

            val parts = reqLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1)?.substringBefore('?').orEmpty()
            val out = socket.getOutputStream()

            // Route /dash/{key}/{value}.m4s
            val dashMatch = Regex("""^/dash/([^/]+)/([^/]+?)(?:\.m4s|\.mp4|\.mp3|\.aac)?$""").find(path)
            if (dashMatch != null) {
                val key = dashMatch.groupValues[1]
                val rawValue = runCatching { URLDecoder.decode(dashMatch.groupValues[2], "UTF-8") }
                    .getOrDefault(dashMatch.groupValues[2])
                val tpl = entries[key] as? Entry.DashTemplate
                if (tpl == null) {
                    sendEmpty(out, 404, "Not Found")
                    return
                }
                val upstream = tpl.mediaTemplate.replace(tpl.placeholder, rawValue)
                relayBinary(upstream, tpl.headers, "video/mp4", method, rangeHeader, out)
                return
            }

            val id = path.trimStart('/')
            val entry = entries[id]
            if (entry == null) {
                sendEmpty(out, 404, "Not Found")
                return
            }

            when (entry) {
                is Entry.InlineText -> {
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: ${entry.contentType}\r\n" +
                        "Content-Length: ${entry.body.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(entry.body)
                    out.flush()
                }

                is Entry.RemotePlaylist -> {
                    val ua = entry.headers["User-Agent"] ?: DEFAULT_UA
                    val fetched = fetchText(entry.url, entry.headers, ua)
                    if (fetched == null || !fetched.second.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U")) {
                        sendEmpty(out, 502, "Bad Gateway")
                        return
                    }
                    val port = ensureStarted()
                    val body = rewriteHlsPlaylist(fetched.second, fetched.first, entry.headers, port)
                        .toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(body)
                    out.flush()
                }

                is Entry.RemoteResource -> {
                    relayBinary(entry.url, entry.headers, entry.fallbackMime, method, rangeHeader, out)
                }

                is Entry.DashTemplate -> sendEmpty(out, 404, "Not Found")
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun relayBinary(
        url: String,
        baseHeaders: Map<String, String>,
        fallbackMime: String,
        method: String,
        rangeHeader: String?,
        out: OutputStream
    ) {
        val variants = headerVariants(baseHeaders)
        var lastCode = 502

        for (attempt in 0..3) {
            val hdrMap = variants.getOrElse(attempt) { variants.first() }
            val req = Request.Builder()
                .url(url)
                .apply {
                    if (method == "HEAD") head() else get()
                    hdrMap.forEach { (k, v) -> header(k, v) }
                    if (!hdrMap.containsKey("Accept")) header("Accept", "*/*")
                    if (!rangeHeader.isNullOrBlank()) header("Range", rangeHeader)
                }
                .build()

            val resp = try {
                client().newCall(req).execute()
            } catch (_: Exception) {
                if (attempt < 3) {
                    runCatching { Thread.sleep(250L * (attempt + 1)) }
                    continue
                }
                sendEmpty(out, 502, "Bad Gateway")
                return
            }

            resp.use { r ->
                lastCode = r.code
                if (r.code == 403 && attempt < variants.lastIndex) {
                    return@use
                }
                if ((r.code == 429 || r.code in 500..599) && attempt < 3) {
                    runCatching { Thread.sleep(300L * (attempt + 1)) }
                    return@use
                }
                if (r.code !in 200..299) {
                    sendEmpty(out, r.code, "Error")
                    return
                }

                val body = r.body
                val len = body?.contentLength() ?: -1L
                val statusText = if (r.code == 206) "Partial Content" else "OK"
                val upstreamMime = r.header("Content-Type").orEmpty()
                val mime = if (upstreamMime.isBlank() || upstreamMime.startsWith("image/", true)) {
                    fallbackMime
                } else {
                    upstreamMime
                }

                val sb = StringBuilder()
                    .append("HTTP/1.1 ").append(r.code).append(' ').append(statusText).append("\r\n")
                    .append("Content-Type: ").append(mime).append("\r\n")
                    .append("Access-Control-Allow-Origin: *\r\n")
                r.header("Content-Range")?.let { sb.append("Content-Range: ").append(it).append("\r\n") }
                r.header("Accept-Ranges")?.let { sb.append("Accept-Ranges: ").append(it).append("\r\n") }
                if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n")
                sb.append("Connection: close\r\n\r\n")

                out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                if (method != "HEAD" && body != null) {
                    val buf = ByteArray(32 * 1024)
                    body.byteStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                out.flush()
                return
            }
        }

        sendEmpty(out, lastCode, "Error")
    }

    private fun sendEmpty(out: OutputStream, code: Int, msg: String) {
        runCatching {
            out.write("HTTP/1.1 $code $msg\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
        }
    }
}
