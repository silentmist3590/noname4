package com.lagradost

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private const val TAG = "MephimChill"
private const val LINK_SEP = "|||"
private const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

private object MephimStreamCrypto {
    fun sha256(b: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(b)

    fun gcmDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray?): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, iv)
        )
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(data)
    }

    fun hexToBytes(s: String): ByteArray {
        val clean = if (s.length % 2 == 0) s else "0$s"
        return ByteArray(clean.length / 2) {
            clean.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }

    fun looksLikePlaylist(t: String?): Boolean {
        if (t == null) return false
        val clean = t.trimStart('\uFEFF').trimStart()
        return clean.startsWith("#EXTM3U") &&
            clean.lines().any { it.isNotBlank() && !it.trimStart().startsWith("#") }
    }

    fun decryptPlaylist(text: String, videoHash: String): String? {
        val clean = text.trimStart('\uFEFF')
        if (!clean.contains("#ENC-AESGCM") && !clean.contains("#EXT-X-B65")) return clean
        val iv = Regex("""iv=([0-9a-fA-F]+)""").find(clean)?.groupValues?.getOrNull(1) ?: return null
        val line = clean.lines().map { it.trim() }
            .lastOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return null
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("stream-derive-v1".toByteArray(), "HmacSHA256"))
        val key = mac.doFinal(videoHash.toByteArray())
        val plain = gcmDecrypt(key, hexToBytes(iv), Base64.decode(line, Base64.DEFAULT), null)
        return String(plain, Charsets.UTF_8)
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
        val origin = originOf(base)
        if (trimmed.startsWith("//")) {
            val scheme = if (base.startsWith("http://", ignoreCase = true)) "http:" else "https:"
            return scheme + trimmed
        }
        if (trimmed.startsWith("/") && origin.isNotEmpty()) {
            return origin + trimmed
        }
        val dir = base.substringBefore('#').substringBefore('?').substringBeforeLast('/') + "/"
        return dir + trimmed
    }

    fun hashOf(embed: String): String =
        Regex("""[?&]hash=([0-9a-fA-F]+)""").find(embed)?.groupValues?.getOrNull(1).orEmpty()
}

/**
 * Proxy HTTP cục bộ trên 127.0.0.1 dùng OkHttp HTTP/2.
 * Giải quyết triệt để 2 cơ chế chặn của streamc.xyz & CDN vệ tinh:
 *  1. Cloudflare chặn 403 nếu request qua HTTP/1.1 hoặc thiếu Referer/Origin.
 *  2. Segment MPEG-TS bị ngụy trang thành .png (Content-Type: image/png).
 */
private object MephimLocalProxy {
    private sealed class ProxyEntry {
        class InlinePlaylist(val body: ByteArray) : ProxyEntry()
        class RemotePlaylist(
            val url: String,
            val embed: String,
            val hashes: List<String>
        ) : ProxyEntry()

        class RemoteSegment(
            val url: String,
            val embed: String,
            val forceMime: String
        ) : ProxyEntry()
    }

    private val seq = AtomicLong(0)
    private val pool = Executors.newCachedThreadPool()
    private val entries = Collections.synchronizedMap(
        object : LinkedHashMap<String, ProxyEntry>(1024, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProxyEntry>?): Boolean =
                size > 60_000
        }
    )

    private var server: ServerSocket? = null
    private var listenPort: Int = -1

    @Volatile
    private var cachedClient: OkHttpClient? = null

    fun client(): OkHttpClient {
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
    private fun ensureStarted(): Int {
        val current = server
        if (current != null && !current.isClosed && listenPort > 0) return listenPort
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
        return listenPort
    }

    fun registerPlaylist(
        rawPlaylist: String,
        baseUrl: String,
        embed: String,
        hashes: List<String>
    ): String {
        val port = ensureStarted()
        val rewritten = rewritePlaylist(rawPlaylist, baseUrl, embed, hashes, port)
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = ProxyEntry.InlinePlaylist(rewritten.toByteArray(Charsets.UTF_8))
        return "http://127.0.0.1:$port/$id"
    }

    private fun registerRemotePlaylist(
        url: String,
        embed: String,
        hashes: List<String>,
        port: Int
    ): String {
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = ProxyEntry.RemotePlaylist(url, embed, hashes)
        return "http://127.0.0.1:$port/$id"
    }

    private fun registerSegment(
        url: String,
        embed: String,
        forceMime: String,
        ext: String,
        port: Int
    ): String {
        val id = "seg_${seq.incrementAndGet()}.$ext"
        entries[id] = ProxyEntry.RemoteSegment(url, embed, forceMime)
        return "http://127.0.0.1:$port/$id"
    }

    private fun detectSegMimeAndExt(url: String): Pair<String, String> {
        val clean = url.substringBefore('#').substringBefore('?').lowercase()
        return when {
            clean.endsWith(".m4s") || clean.endsWith(".mp4") -> "video/mp4" to "m4s"
            clean.endsWith(".aac") -> "audio/aac" to "aac"
            clean.endsWith(".vtt") -> "text/vtt; charset=utf-8" to "vtt"
            clean.endsWith(".key") -> "application/octet-stream" to "key"
            else -> "video/mp2t" to "ts"
        }
    }

    private fun rewritePlaylist(
        text: String,
        baseUrl: String,
        embed: String,
        hashes: List<String>,
        port: Int
    ): String {
        val lines = text.trimStart('\uFEFF').lines()
        val out = StringBuilder(text.length + 512)
        var nextIsVariant = false
        val uriAttrRegex = Regex("""URI="([^"]+)"""")

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> {
                    out.append('\n')
                }

                trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) -> {
                    if (trimmed.contains("URI=\"")) {
                        val replaced = uriAttrRegex.replace(trimmed) { mr ->
                            val abs = MephimStreamCrypto.resolveUrl(baseUrl, mr.groupValues[1])
                            val proxied = registerRemotePlaylist(abs, embed, hashes, port)
                            """URI="$proxied""""
                        }
                        out.append(replaced).append('\n')
                    } else {
                        nextIsVariant = true
                        out.append(trimmed).append('\n')
                    }
                }

                trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    val replaced = uriAttrRegex.replace(trimmed) { mr ->
                        val abs = MephimStreamCrypto.resolveUrl(baseUrl, mr.groupValues[1])
                        val proxied = when {
                            trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ->
                                registerRemotePlaylist(abs, embed, hashes, port)
                            trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) ->
                                registerSegment(abs, embed, "video/mp4", "mp4", port)
                            else ->
                                registerSegment(abs, embed, "application/octet-stream", "key", port)
                        }
                        """URI="$proxied""""
                    }
                    out.append(replaced).append('\n')
                }

                trimmed.startsWith("#") -> {
                    out.append(trimmed).append('\n')
                }

                else -> {
                    val abs = MephimStreamCrypto.resolveUrl(baseUrl, trimmed)
                    val proxied = if (nextIsVariant) {
                        nextIsVariant = false
                        registerRemotePlaylist(abs, embed, hashes, port)
                    } else {
                        val (mime, ext) = detectSegMimeAndExt(abs)
                        registerSegment(abs, embed, mime, ext, port)
                    }
                    out.append(proxied).append('\n')
                }
            }
        }
        return out.toString()
    }

    fun fetchTextWithHttp2(
        url: String,
        referer: String,
        sendOrigin: Boolean = true,
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<Int, String>? {
        val origin = MephimStreamCrypto.originOf(referer)

        fun execute(ref: String, withOrigin: Boolean): Pair<Int, String>? {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "*/*")
                .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
            if (ref.isNotBlank()) reqBuilder.header("Referer", ref)
            if (withOrigin && origin.isNotBlank()) reqBuilder.header("Origin", origin)
            extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

            return runCatching {
                client().newCall(reqBuilder.build()).execute().use { resp ->
                    resp.code to (resp.body?.string() ?: "")
                }
            }.getOrNull()
        }

        val first = execute(referer, sendOrigin)
        if (first != null && first.first == 403 && origin.isNotBlank()) {
            val altRef = if (referer != "$origin/") "$origin/" else referer
            execute(altRef, false)?.let { return it }
        }
        return first
    }

    fun postJsonWithHttp2(
        url: String,
        jsonBody: String,
        embed: String
    ): Pair<Int, String>? {
        val origin = MephimStreamCrypto.originOf(embed)
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
            .apply {
                if (origin.isNotBlank()) header("Origin", origin)
                if (embed.isNotBlank()) header("Referer", embed)
            }
            .build()

        return runCatching {
            client().newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
        }.getOrNull()
    }

    fun probeFirstSegment(playlistText: String, baseUrl: String, embed: String): Boolean {
        val firstSeg = playlistText.lines()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return false

        // Master playlist trỏ sang variant con sẽ giải mã/probe ở RemotePlaylist
        if (playlistText.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return true

        val abs = MephimStreamCrypto.resolveUrl(baseUrl, firstSeg)
        val origin = MephimStreamCrypto.originOf(embed)
        val referers = listOf(embed, if (origin.isNotBlank()) "$origin/" else "")
            .filter { it.isNotBlank() }
            .distinct()

        for (ref in referers) {
            val req = Request.Builder()
                .url(abs)
                .header("User-Agent", UA)
                .header("Accept", "*/*")
                .header("Referer", ref)
                .apply { if (origin.isNotBlank()) header("Origin", origin) }
                .header("Range", "bytes=0-63")
                .build()

            val ok = runCatching {
                client().newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body ?: return@use false
                    val buf = ByteArray(64)
                    val n = body.byteStream().read(buf)
                    if (n <= 0) return@use false
                    val head = String(buf, 0, n, Charsets.UTF_8).trimStart()
                    !head.startsWith("<!doctype", ignoreCase = true) &&
                        !head.startsWith("<html", ignoreCase = true)
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            var rangeHeader: String? = null
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                val colon = h.indexOf(':')
                if (colon > 0) {
                    val key = h.substring(0, colon).trim()
                    if (key.equals("Range", ignoreCase = true)) {
                        rangeHeader = h.substring(colon + 1).trim()
                    }
                }
            }

            val reqParts = requestLine.split(" ")
            val method = reqParts.getOrNull(0)?.uppercase() ?: "GET"
            val id = reqParts.getOrNull(1)?.trimStart('/')?.substringBefore('?')
            val entry = id?.let { entries[it] }
            val out = socket.getOutputStream()

            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            when (entry) {
                is ProxyEntry.InlinePlaylist -> {
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${entry.body.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(entry.body)
                    out.flush()
                }

                is ProxyEntry.RemotePlaylist -> {
                    val fetched = fetchTextWithHttp2(entry.url, entry.embed, sendOrigin = true)
                    if (fetched == null || fetched.first !in 200..299) {
                        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                    var body = fetched.second
                    if (body.contains("#ENC-AESGCM") || body.contains("#EXT-X-B65")) {
                        var decoded: String? = null
                        for (h in entry.hashes) {
                            val candidate = runCatching {
                                MephimStreamCrypto.decryptPlaylist(body, h)
                            }.getOrNull()
                            if (MephimStreamCrypto.looksLikePlaylist(candidate)) {
                                decoded = candidate
                                break
                            }
                        }
                        if (decoded == null) {
                            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                            return
                        }
                        body = decoded
                    }
                    if (!MephimStreamCrypto.looksLikePlaylist(body)) {
                        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                    val rewrittenBytes = rewritePlaylist(
                        body,
                        entry.url,
                        entry.embed,
                        entry.hashes,
                        ensureStarted()
                    ).toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${rewrittenBytes.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(rewrittenBytes)
                    out.flush()
                }

                is ProxyEntry.RemoteSegment -> {
                    relaySegment(entry, method, rangeHeader, out)
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun relaySegment(
        entry: ProxyEntry.RemoteSegment,
        method: String,
        rangeHeader: String?,
        out: OutputStream
    ) {
        val origin = MephimStreamCrypto.originOf(entry.embed)
        val referers = listOf(entry.embed, if (origin.isNotBlank()) "$origin/" else "")
            .filter { it.isNotBlank() }
            .distinct()

        for (i in referers.indices) {
            val req = Request.Builder()
                .url(entry.url)
                .apply {
                    if (method == "HEAD") head() else get()
                    header("User-Agent", UA)
                    header("Accept", "*/*")
                    header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
                    header("Referer", referers[i])
                    if (origin.isNotBlank()) header("Origin", origin)
                    if (!rangeHeader.isNullOrBlank()) header("Range", rangeHeader)
                }
                .build()

            val resp = try {
                client().newCall(req).execute()
            } catch (_: Exception) {
                null
            }

            if (resp == null) continue

            resp.use { r ->
                if (r.code == 403 && i < referers.lastIndex) {
                    return@use
                }
                if (r.code !in 200..299) {
                    out.write("HTTP/1.1 ${r.code} Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val body = r.body
                val len = body?.contentLength() ?: -1L
                val statusText = if (r.code == 206) "Partial Content" else "OK"
                val hdr = StringBuilder()
                    .append("HTTP/1.1 ").append(r.code).append(' ').append(statusText).append("\r\n")
                    .append("Content-Type: ").append(entry.forceMime).append("\r\n")
                    .append("Access-Control-Allow-Origin: *\r\n")
                r.header("Content-Range")?.let { hdr.append("Content-Range: ").append(it).append("\r\n") }
                r.header("Accept-Ranges")?.let { hdr.append("Accept-Ranges: ").append(it).append("\r\n") }
                if (len >= 0) hdr.append("Content-Length: ").append(len).append("\r\n")
                hdr.append("Connection: close\r\n\r\n")

                out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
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

        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }
}

class MephimChillProvider(
    private val appContext: Context? = null
) : MainAPI() {

    companion object {
        @Volatile
        var savedContext: Context? = null
    }

    init {
        appContext?.let { savedContext = it }
    }

    // ===== Thông tin cơ bản =====
    override var mainUrl = "https://mephimchill.online"
    override var name = "Mê Phim Chill"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val usesWebView = true

    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama
    )

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "vi-VN,vi;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        )

    private fun resolveContext(): Context? {
        appContext?.let { return it }
        savedContext?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    // ===== Copy clipboard để debug =====
    private fun copyToClipboard(label: String, text: String) {
        val ctx = resolveContext() ?: return
        try {
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (e: Exception) {
            Log.d(TAG, "copyToClipboard lỗi: ${e.message}")
        }
    }

    // ===== HTTP an toàn (timeout + CloudflareKiller) =====
    private suspend fun safeGet(
        url: String,
        referer: String = "$mainUrl/",
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val headers = defaultHeaders + extraHeaders + mapOf("Referer" to referer)
        return withTimeoutOrNull(15_000L) {
            val first = runCatching { app.get(url, headers = headers) }.getOrNull()
            if (first != null && first.code !in 400..499 &&
                !first.text.contains("Just a moment", ignoreCase = true) &&
                first.text.length > 1000
            ) {
                return@withTimeoutOrNull first.text
            }
            val second = runCatching {
                app.get(url, headers = headers, interceptor = CloudflareKiller()).text
            }.getOrNull()
            second ?: first?.text ?: ""
        } ?: ""
    }

    private fun parseHtml(html: String): Document = Jsoup.parse(html, mainUrl)

    // ===== 5 hàng phim =====
    override val mainPage = mainPageOf(
        "$mainUrl/the-loai/hanh-dong" to "Hành Động",
        "$mainUrl/the-loai/phim-hai" to "Hài",
        "$mainUrl/the-loai/co-trang" to "Cổ Trang",
        "$mainUrl/the-loai/chien-tranh" to "Chiến Tranh",
        "$mainUrl/the-loai/phim-18" to "Phim 18+"
    )

    // ===== Trích xuất poster =====
    private fun extractPosterUrl(anchor: Element): String {
        val imgs = anchor.select("img")
        if (imgs.isEmpty()) return ""
        val posterImg = imgs.firstOrNull { img ->
            val alt = img.attr("alt").lowercase()
            val cls = img.className().lowercase()
            val src = img.attr("src").lowercase()
            !alt.contains("icon") && !alt.contains("play") &&
                !cls.contains("play") && !src.contains("play-button")
        } ?: return ""
        val rawUrl = posterImg.attr("data-src").ifBlank {
            posterImg.attr("data-original").ifBlank { posterImg.attr("src") }
        }
        if (rawUrl.isBlank()) return ""
        if (rawUrl.contains("/_next/image") && rawUrl.contains("url=")) {
            val encoded = rawUrl.substringAfter("url=").substringBefore("&")
            try {
                val decoded = URLDecoder.decode(encoded, "UTF-8")
                if (decoded.startsWith("http")) return decoded
            } catch (_: Exception) {
            }
        }
        return fixUrl(rawUrl)
    }

    // ===== Trích xuất danh sách phim =====
    private fun extractMovies(html: String): List<SearchResponse> {
        val document = parseHtml(html)
        val selectorCandidates = listOf(
            "a[href^=/phim/]", "a[href*=/phim/]",
            "div.movie-item a", "article.movie-item a", "div.item-movie a"
        )
        for (selector in selectorCandidates) {
            val anchors = document.select(selector)
            if (anchors.isEmpty()) continue
            val items = anchors.mapNotNull { anchor ->
                val href = anchor.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!href.contains("/phim/")) return@mapNotNull null
                val title = anchor.selectFirst(
                    "h1, h2, h3, h4, .title, .name, .movie-title, .text-yellowMain"
                )?.text()?.trim()
                    ?: anchor.text().trim().takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val poster = extractPosterUrl(anchor)
                newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
                    this.posterUrl = poster
                }
            }.distinctBy { it.url }
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = "${request.data}?page=$page"
            val html = safeGet(url)
            if (html.length < 1000) return newHomePageResponse(request.name, emptyList())
            newHomePageResponse(request.name, extractMovies(html))
        } catch (_: CancellationException) {
            newHomePageResponse(request.name, emptyList())
        } catch (e: Exception) {
            Log.d(TAG, "getMainPage lỗi: ${e.message}")
            newHomePageResponse(request.name, emptyList())
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val html = safeGet("$mainUrl/tim-kiem?name=$encoded")
            extractMovies(html)
        } catch (_: Exception) {
            emptyList()
        }
    }

    // =====================================================================
    // ===== RSC PAYLOAD PARSING =====
    // =====================================================================

    private fun unescapeJsString(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            try {
                                sb.append(s.substring(i + 2, i + 6).toInt(16).toChar())
                                i += 6
                            } catch (_: Exception) {
                                sb.append(c); i++
                            }
                        } else {
                            sb.append(c); i++
                        }
                    }
                    else -> { sb.append(s[i + 1]); i += 2 }
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    private fun extractEpisodesArrayText(text: String): String? {
        val marker = "\"episodes\":"
        val startIdx = text.indexOf(marker)
        if (startIdx == -1) return null

        var idx = startIdx + marker.length
        while (idx < text.length && text[idx] != '[') idx++
        if (idx >= text.length) return null

        var depth = 0
        var inString = false
        var escape = false

        for (i in idx until text.length) {
            val c = text[i]
            if (escape) { escape = false; continue }
            if (c == '\\' && inString) { escape = true; continue }
            if (c == '"') { inString = !inString; continue }
            if (inString) continue

            when (c) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return text.substring(idx, i + 1)
                }
            }
        }
        return null
    }

    private fun tryParseEpisodes(jsonText: String): JSONArray? {
        try { return JSONArray(jsonText) } catch (_: Exception) { }
        try {
            val unwrapped = JSONObject("{\"v\":$jsonText}").getString("v")
            return JSONArray(unwrapped)
        } catch (_: Exception) { }
        return null
    }

    private fun extractEpisodesFromHtml(html: String): JSONArray? {
        val pushRegex = Regex("""self\.__next_f\.push\(\[1\s*,\s*"((?:[^"\\]|\\.)*)"\]\)""")
        val chunks = pushRegex.findAll(html).map { it.groupValues[1] }.toList()

        for (chunk in chunks) {
            val s1 = unescapeJsString(chunk)
            extractEpisodesArrayText(s1)?.let { arrText ->
                tryParseEpisodes(arrText)?.let { return it }
            }
            val s2 = unescapeJsString(s1)
            if (s2 != s1) {
                extractEpisodesArrayText(s2)?.let { arrText ->
                    tryParseEpisodes(arrText)?.let { return it }
                }
            }
        }
        return null
    }

    // ===== load() =====
    override suspend fun load(url: String): LoadResponse? {
        return try {
            val html = safeGet(url)
            val doc = parseHtml(html)

            val title = doc.selectFirst("h1")?.text()?.trim() ?: return null
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst("img.poster, div.poster img")?.let {
                    it.attr("data-src").ifBlank { it.attr("src") }
                }
            val description = doc.selectFirst("meta[name=description]")?.attr("content")
                ?: doc.selectFirst("div.description, div.content, div.plot")?.text()?.trim()
            val year = doc.selectFirst("span.year, a.year")?.text()?.toIntOrNull()

            val episodesArr = extractEpisodesFromHtml(html)
            val episodes = mutableListOf<Episode>()

            if (episodesArr != null) {
                for (i in 0 until episodesArr.length()) {
                    val server = episodesArr.optJSONObject(i) ?: continue
                    val serverName = server.optString("server_name", "Server ${i + 1}")
                        .ifBlank { "Server ${i + 1}" }
                    val items = server.optJSONArray("items") ?: continue
                    for (j in 0 until items.length()) {
                        val item = items.optJSONObject(j) ?: continue
                        val itemName = item.optString("name", "FULL").ifBlank { "FULL" }
                        val embed = item.optString("embed").ifBlank {
                            item.optString("embed_url").ifBlank {
                                item.optString("player_url")
                            }
                        }.trim()
                        val m3u8 = item.optString("m3u8").trim()
                        if (embed.isBlank() && m3u8.isBlank()) continue

                        val epData = if (m3u8.isNotBlank() && embed.isNotBlank()) {
                            "$m3u8$LINK_SEP$embed"
                        } else {
                            embed.ifBlank { m3u8 }
                        }
                        val epName = if (items.length() == 1) serverName else "$serverName - $itemName"
                        val epNum = Regex("""(\d+)""").find(itemName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                            ?: (episodes.size + 1)
                        episodes.add(
                            newEpisode(epData) {
                                this.name = epName
                                this.episode = epNum
                            }
                        )
                    }
                }
            }

            when {
                episodes.isEmpty() -> {
                    newMovieLoadResponse(title, url, TvType.Movie, url) {
                        this.posterUrl = poster?.let { fixUrl(it) }
                        this.plot = description
                        this.year = year
                    }
                }
                episodes.size == 1 -> {
                    newMovieLoadResponse(title, url, TvType.Movie, episodes[0].data) {
                        this.posterUrl = poster?.let { fixUrl(it) }
                        this.plot = description
                        this.year = year
                    }
                }
                else -> {
                    newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                        this.posterUrl = poster?.let { fixUrl(it) }
                        this.plot = description
                        this.year = year
                    }
                }
            }
        } catch (_: CancellationException) {
            null
        } catch (e: Exception) {
            Log.d(TAG, "load lỗi: ${e.message}")
            null
        }
    }

    // =====================================================================
    // ===== MULTI-TIER STREAM EXTRACTION & LOCAL PROXY =====
    // =====================================================================

    private class StreamResult(
        val playlistText: String,
        val baseUrl: String,
        val hashes: List<String>,
        val via: String
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debugLog = StringBuilder()
        fun log(msg: String) {
            Log.d(TAG, msg)
            debugLog.appendLine(msg)
        }

        try {
            log("=== loadLinks BẮT ĐẦU ===")
            log("data = $data")

            val parts = data.split(LINK_SEP, limit = 2)
            var apiM3u8 = (if (parts.size == 2) parts[0] else "").trim()
                .takeIf { it.contains(".m3u8", ignoreCase = true) }
            var embedUrl = (if (parts.size == 2) parts[1] else data).trim()

            if (parts.size == 1 && data.contains(".m3u8", ignoreCase = true) && !data.contains("embed", ignoreCase = true)) {
                apiM3u8 = data.trim()
            }

            val looksLikeEmbed = embedUrl.contains("embed.php", ignoreCase = true) ||
                embedUrl.contains("/embed/", ignoreCase = true) ||
                embedUrl.contains("streamc.", ignoreCase = true) ||
                embedUrl.contains("/player", ignoreCase = true) ||
                embedUrl.contains(".m3u8", ignoreCase = true)

            if (!looksLikeEmbed && embedUrl.startsWith("http")) {
                log("data là trang phim -> trích xuất embed từ RSC")
                val html = safeGet(embedUrl)
                val arr = extractEpisodesFromHtml(html)
                if (arr != null && arr.length() > 0) {
                    val item = arr.optJSONObject(0)?.optJSONArray("items")?.optJSONObject(0)
                    val extractedEmbed = item?.optString("embed").orEmpty().ifBlank {
                        item?.optString("embed_url").orEmpty().ifBlank {
                            item?.optString("player_url").orEmpty()
                        }
                    }.trim()
                    val extractedM3u8 = item?.optString("m3u8").orEmpty().trim()
                    if (extractedM3u8.contains(".m3u8", ignoreCase = true)) apiM3u8 = extractedM3u8
                    if (extractedEmbed.isNotBlank()) {
                        embedUrl = extractedEmbed
                        log("trích xuất embed: $embedUrl")
                    }
                }
            }

            if (embedUrl.isBlank() || !embedUrl.startsWith("http")) {
                log("❌ KHÔNG CÓ URL HỢP LỆ")
                copyToClipboard("MephimChill Debug", debugLog.toString())
                return false
            }

            val embedRef = if (embedUrl.contains(".m3u8", ignoreCase = true)) "$mainUrl/" else embedUrl

            for (tier in listOf("api", "bootstrap", "data-obf", "scan", "webview")) {
                val st = runCatching {
                    when (tier) {
                        "api" -> apiM3u8?.let { direct(it, embedRef, "api") }
                        "bootstrap" -> viaBootstrap(embedUrl, ::log)
                        "data-obf" -> viaDataObf(embedUrl)
                        "scan" -> viaScan(embedUrl)
                        else -> viaWebView(embedUrl, ::log)
                    }
                }.onFailure {
                    log("tầng $tier lỗi: ${it.javaClass.simpleName}: ${it.message?.take(120)}")
                }.getOrNull()

                if (st == null) {
                    if (tier != "api" || apiM3u8 != null) {
                        log("tầng $tier: không có kết quả")
                    }
                    continue
                }

                log("tầng $tier thành công (${st.via})")
                if (emit(st, embedRef, callback)) {
                    log("✅ TRẢ LINK THÀNH CÔNG qua ${st.via}")
                    copyToClipboard("MephimChill Debug", debugLog.toString())
                    return true
                }
            }

            log("❌ KHÔNG TRÍCH XUẤT ĐƯỢC LINK")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false
        } catch (_: CancellationException) {
            log("bị hủy")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false
        } catch (e: Exception) {
            log("lỗi: ${e.message}")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false
        }
    }

    private suspend fun emit(
        st: StreamResult,
        embed: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean = runCatching {
        val proxyUrl = MephimLocalProxy.registerPlaylist(
            st.playlistText,
            st.baseUrl,
            embed,
            st.hashes
        )
        callback(
            newExtractorLink(
                source = name,
                name = name,
                url = proxyUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = embed
                this.quality = Qualities.Unknown.value
            }
        )
        true
    }.getOrDefault(false)

    private fun direct(
        url: String,
        embed: String,
        via: String,
        hashes: List<String> = emptyList()
    ): StreamResult? {
        val (code, body) = MephimLocalProxy.fetchTextWithHttp2(url, embed, sendOrigin = true) ?: return null
        if (code !in 200..299 || body.isBlank()) return null

        val tryHashes = (hashes + MephimStreamCrypto.hashOf(embed)).filter { it.isNotBlank() }.distinct()
        val resolvedText = if (body.contains("#ENC-AESGCM") || body.contains("#EXT-X-B65")) {
            var decoded: String? = null
            for (h in tryHashes) {
                val plain = runCatching { MephimStreamCrypto.decryptPlaylist(body, h) }.getOrNull()
                if (MephimStreamCrypto.looksLikePlaylist(plain)) {
                    decoded = plain
                    break
                }
            }
            decoded ?: return null
        } else {
            if (!MephimStreamCrypto.looksLikePlaylist(body)) return null
            body
        }

        if (!MephimLocalProxy.probeFirstSegment(resolvedText, url, embed)) {
            Log.d(TAG, "$via: probe segment đầu tiên thất bại")
            return null
        }
        return StreamResult(resolvedText, url, tryHashes, via)
    }

    // ----- Tầng 2: bootstrap (+ fallback action=issue khi không có preissued)
    private fun viaBootstrap(embed: String, log: (String) -> Unit): StreamResult? {
        val origin = MephimStreamCrypto.originOf(embed).takeIf { it.isNotBlank() } ?: return null
        val (shellCode, shellHtml) = MephimLocalProxy.fetchTextWithHttp2(
            embed,
            "$mainUrl/",
            sendOrigin = false
        ) ?: return null
        if (shellCode !in 200..299 || shellHtml.isBlank()) {
            log("bootstrap: GET embed trả code=$shellCode len=${shellHtml.length}")
            return null
        }

        val cfg = Regex("""<script id="stream-bootstrap"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(shellHtml)?.groupValues?.getOrNull(1) ?: return null
        val api = runCatching { JSONObject(cfg).optString("api") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: embed

        for (pFmt in listOf("hls", "aesgcm-v2")) {
            val body = JSONObject().apply {
                put("action", "bootstrap")
                put("referrer", "$mainUrl/")
                put("frame_origins", JSONArray().put(mainUrl))
                put("request_grant", true)
                put("playlist_format", pFmt)
                put("pretty_url", true)
                put("path_chunks", true)
                put("bootstrap_format", "aesgcm-v1")
            }.toString()

            val (postCode, postText) = MephimLocalProxy.postJsonWithHttp2(api, body, embed) ?: continue
            if (postCode !in 200..299 || postText.isBlank()) {
                log("bootstrap-$pFmt: POST trả code=$postCode")
                continue
            }

            var j = runCatching { JSONObject(postText) }.getOrNull() ?: continue
            if (j.optString("format") == "aesgcm-v1") {
                val aad = "stream-bootstrap-v1\n$api".toByteArray()
                val plain = MephimStreamCrypto.gcmDecrypt(
                    MephimStreamCrypto.sha256(aad),
                    MephimStreamCrypto.hexToBytes(j.getString("iv")),
                    Base64.decode(j.getString("data"), Base64.DEFAULT),
                    aad
                )
                j = JSONObject(String(plain, Charsets.UTF_8))
            }

            val video = j.optString("video").ifBlank { MephimStreamCrypto.hashOf(embed) }
            var playlist = j.optJSONObject("preissued")?.optString("playlist")?.takeIf { it.isNotBlank() }
            val turnstileEnabled = j.optBoolean("turnstileEnabled", false)

            if (playlist == null && !turnstileEnabled) {
                val bootToken = j.optString("bootstrap").takeIf { it.isNotBlank() }
                if (bootToken != null) {
                    val issueBody = JSONObject().apply {
                        put("action", "issue")
                        put("bootstrap", bootToken)
                        put("turnstile_response", "")
                        put("frame_origins", JSONArray().put(mainUrl))
                        put("playlist_format", pFmt)
                        put("pretty_url", true)
                        put("path_chunks", true)
                    }.toString()
                    val (iCode, iText) = MephimLocalProxy.postJsonWithHttp2(api, issueBody, embed) ?: (0 to "")
                    if (iCode in 200..299 && iText.isNotBlank()) {
                        playlist = runCatching { JSONObject(iText).optString("playlist") }
                            .getOrNull()?.takeIf { it.isNotBlank() }
                    }
                }
            }

            if (playlist != null) {
                direct(playlist, embed, "bootstrap-$pFmt", listOf(video))?.let { return it }
            }

            if (turnstileEnabled) {
                log("bootstrap: turnstileEnabled=true (gốc $origin) -> chuyển sang WebView")
                return null
            }
        }
        return null
    }

    // ----- Tầng 3: data-obf (kiểu cũ)
    private fun viaDataObf(embed: String): StreamResult? {
        val origin = MephimStreamCrypto.originOf(embed).takeIf { it.isNotBlank() } ?: return null
        val (code, html) = MephimLocalProxy.fetchTextWithHttp2(embed, "$mainUrl/", sendOrigin = false)
            ?: return null
        if (code !in 200..299) return null
        val obf = Regex("""data-obf="([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: return null
        val j = JSONObject(String(Base64.decode(obf, Base64.DEFAULT)))
        val sub = j.optString("sUb").takeIf { it.isNotBlank() } ?: return null
        return direct("$origin/$sub.m3u8", embed, "data-obf", listOf(j.optString("hD")))
    }

    // ----- Tầng 4: quét HTML (kể cả iframe con)
    private fun viaScan(embed: String): StreamResult? {
        val seen = mutableSetOf<String>()
        fun scan(url: String, depth: Int): StreamResult? {
            if (!seen.add(url) || depth > 1) return null
            val (_, htmlRaw) = MephimLocalProxy.fetchTextWithHttp2(url, "$mainUrl/", sendOrigin = false)
                ?: return null
            val html = htmlRaw.replace("\\/", "/")
            for (m in Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""").findAll(html)) {
                direct(m.value, embed, "scan", listOf(MephimStreamCrypto.hashOf(embed)))?.let { return it }
            }
            for (m in Regex("""<iframe[^>]+src=["']([^"']+)["']""").findAll(html)) {
                val src = m.groupValues[1].let { if (it.startsWith("//")) "https:$it" else it }
                if (src.startsWith("http")) scan(src, depth + 1)?.let { return it }
            }
            return null
        }
        return scan(embed, 0)
    }

    // ----- Tầng 5: WebView Sniffer (vượt Turnstile + bắt playlist mã hóa/đã giải mã)
    private val adUrlPatterns = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "googletagmanager.com", "google-analytics.com", "popads.net",
        "propellerads.com", "popcash.net", "adsterra.com", "adcash.com",
        "bundlemoviepumice.com", "/ads.js", "vast.js"
    )

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun viaWebView(embed: String, log: (String) -> Unit): StreamResult? {
        val signedPlaylistRegex = Regex(
            """\.m3u8(\?|$|#)|/conf\.php\?t=|^https?://[^/]*streamc[^/]*/(?:[A-Za-z0-9_-]{180}/){0,30}[A-Za-z0-9_-]{80,}(?:\?d)?$""",
            RegexOption.IGNORE_CASE
        )
        val assetSkipRegex = Regex(
            """\.(js|css|woff2?|ttf|svg|ico|png|jpe?g|webp|gif)(\?|$)|/assets/""",
            RegexOption.IGNORE_CASE
        )
        val embedHost = Regex("""^https?://([^/]+)""").find(embed)?.groupValues?.getOrNull(1).orEmpty()

        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val act = CommonActivity.activity
                val ctx = act ?: resolveContext()
                if (ctx == null) {
                    log("webview: không có Context")
                    cont.resume(null)
                    return@post
                }

                try {
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    val finished = AtomicBoolean(false)
                    val tapStarted = AtomicBoolean(false)
                    val probedUrls = Collections.synchronizedSet(HashSet<String>())
                    val jsVideoHash = AtomicReference(MephimStreamCrypto.hashOf(embed))

                    fun finish(res: StreamResult?) {
                        if (!finished.compareAndSet(false, true)) return
                        handler.removeCallbacksAndMessages(null)
                        runCatching {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        }
                        cont.resume(res)
                    }

                    val hookJs = """
                        (function(){
                            if (window.__mephimHooked) return;
                            window.__mephimHooked = true;
                            try { window.open = function(){ return null; }; } catch(e){}
                            try {
                                var origDecode = TextDecoder.prototype.decode;
                                TextDecoder.prototype.decode = function(input, opts){
                                    var out = origDecode.apply(this, arguments);
                                    try {
                                        if (typeof out === 'string' && out.indexOf('#EXTM3U') === 0 && out.length > 30) {
                                            if (!window.__mephimSent && window.MephimBridge) {
                                                window.__mephimSent = true;
                                                window.MephimBridge.onPlaylistText(out, String(window.videoHash || ''), String(location.href));
                                            }
                                        }
                                    } catch(ex){}
                                    return out;
                                };
                            } catch(e){}
                            try {
                                var origText = Response.prototype.text;
                                Response.prototype.text = function(){
                                    var respUrl = this.url || '';
                                    return origText.apply(this, arguments).then(function(txt){
                                        try {
                                            if (typeof txt === 'string' && txt.indexOf('#EXTM3U') === 0 &&
                                                txt.indexOf('#ENC-AESGCM') === -1 && txt.indexOf('#EXT-X-B65') === -1 &&
                                                !window.__mephimSent && window.MephimBridge) {
                                                window.__mephimSent = true;
                                                window.MephimBridge.onPlaylistText(txt, String(window.videoHash || ''), String(respUrl || location.href));
                                            }
                                        } catch(ex){}
                                        return txt;
                                    });
                                };
                            } catch(e){}
                        })();
                    """.trimIndent()

                    val autoPlayJs = """
                        (function(){
                            try {
                                if (window.MephimBridge && window.videoHash) {
                                    window.MephimBridge.onVideoHash(String(window.videoHash));
                                }
                                var btn = document.querySelector('.jw-display-icon-container, .jw-icon-playback, button[aria-label*="Phát"], button[aria-label*="Play"]');
                                if (btn) btn.click();
                                var v = document.querySelector('video');
                                if (v && v.paused) {
                                    v.muted = true;
                                    var p = v.play();
                                    if (p && p.catch) p.catch(function(){});
                                }
                            } catch(e){}
                        })();
                    """.trimIndent()

                    val bridge = object {
                        @JavascriptInterface
                        fun onVideoHash(vh: String?) {
                            if (!vh.isNullOrBlank()) jsVideoHash.set(vh.trim())
                        }

                        @JavascriptInterface
                        fun onPlaylistText(text: String?, vh: String?, baseUrl: String?) {
                            if (finished.get() || text.isNullOrBlank()) return
                            if (!vh.isNullOrBlank()) jsVideoHash.set(vh.trim())
                            if (!MephimStreamCrypto.looksLikePlaylist(text)) return
                            if (text.contains("#ENC-AESGCM") || text.contains("#EXT-X-B65")) return
                            val resolvedBase = baseUrl?.takeIf { it.startsWith("http") } ?: embed
                            Thread {
                                if (finished.get()) return@Thread
                                if (MephimLocalProxy.probeFirstSegment(text, resolvedBase, embed)) {
                                    val st = StreamResult(
                                        playlistText = text,
                                        baseUrl = resolvedBase,
                                        hashes = listOf(
                                            jsVideoHash.get(),
                                            MephimStreamCrypto.hashOf(embed)
                                        ).filter { it.isNotBlank() }.distinct(),
                                        via = "webview-js"
                                    )
                                    handler.post { finish(st) }
                                }
                            }.apply { isDaemon = true }.start()
                        }
                    }

                    wv.addJavascriptInterface(bridge, "MephimBridge")

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = UA
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message?
                        ): Boolean = false
                    }

                    var taps = 0
                    fun tapLoop() {
                        if (finished.get()) return
                        taps++
                        runCatching {
                            wv.evaluateJavascript(hookJs, null)
                            wv.evaluateJavascript(autoPlayJs, null)
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                            val u = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle()
                            u.recycle()
                        }
                        if (taps < 12) handler.postDelayed({ tapLoop() }, 1600)
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            runCatching { wv.evaluateJavascript(hookJs, null) }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            runCatching {
                                wv.evaluateJavascript(hookJs, null)
                                wv.evaluateJavascript(autoPlayJs, null)
                            }
                            if (tapStarted.compareAndSet(false, true)) {
                                handler.postDelayed({ tapLoop() }, 1500)
                            }
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            if (finished.get()) return null
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http", ignoreCase = true)) return null

                            if (adUrlPatterns.any { u.contains(it, ignoreCase = true) }) {
                                return WebResourceResponse(
                                    "text/plain",
                                    "utf-8",
                                    ByteArrayInputStream(ByteArray(0))
                                )
                            }

                            if (!assetSkipRegex.containsMatchIn(u) &&
                                signedPlaylistRegex.containsMatchIn(u) &&
                                probedUrls.add(u)
                            ) {
                                Thread {
                                    if (finished.get()) return@Thread
                                    val hashes = listOf(
                                        jsVideoHash.get(),
                                        MephimStreamCrypto.hashOf(embed)
                                    ).filter { it.isNotBlank() }.distinct()
                                    val st = direct(u, embed, "webview-net", hashes)
                                    if (st != null && !finished.get()) {
                                        handler.post { finish(st) }
                                    }
                                }.apply { isDaemon = true }.start()
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val u = request?.url?.toString() ?: return false
                            if (adUrlPatterns.any { u.contains(it, ignoreCase = true) }) return true
                            if (request.isForMainFrame) {
                                val allow = u.contains("streamc", ignoreCase = true) ||
                                    u.contains("challenges.cloudflare.com", ignoreCase = true) ||
                                    u.contains("mephimchill", ignoreCase = true) ||
                                    (embedHost.isNotBlank() && u.contains(embedHost, ignoreCase = true))
                                return !allow
                            }
                            return false
                        }
                    }

                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    runCatching {
                        act?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    }

                    handler.postDelayed({ finish(null) }, 24_000L)
                    wv.loadUrl(embed, mapOf("Referer" to "$mainUrl/"))
                } catch (e: Exception) {
                    log("webview lỗi: ${e.message}")
                    cont.resume(null)
                }
            }
        }
    }

    // ===== Chuẩn hoá URL =====
    private fun fixUrl(url: String): String {
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
    }
}
