package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

private const val TAG = "VidRift"
private const val EMBED_ORIGIN = "https://embed.vidrift.net"
private const val PARENT_REFERER = "https://vidrift.net/"
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

private object VidRiftLocalProxy {
    private sealed class ProxyEntry {
        class InlinePlaylist(val body: ByteArray) : ProxyEntry()
        class RemotePlaylist(val url: String, val referer: String) : ProxyEntry()
        class RemoteSegment(val url: String, val referer: String, val forceMime: String) : ProxyEntry()
        class RemoteSubtitle(val url: String, val referer: String) : ProxyEntry()
    }

    private val seq = AtomicLong(0)
    private val pool = Executors.newCachedThreadPool()
    private val entries = Collections.synchronizedMap(
        object : LinkedHashMap<String, ProxyEntry>(2048, 0.75f, true) {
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
    fun ensureStarted(): Int {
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
        val uriResolved = runCatching {
            URI(base).resolve(trimmed.replace(" ", "%20")).toString()
        }.getOrNull()
        if (!uriResolved.isNullOrBlank()) return uriResolved

        val origin = originOf(base)
        if (trimmed.startsWith("/") && origin.isNotEmpty()) {
            return origin + trimmed
        }
        val dir = base.substringBefore('#').substringBefore('?').substringBeforeLast('/') + "/"
        return dir + trimmed
    }

    fun originOf(url: String): String =
        Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.getOrNull(1).orEmpty()

    fun registerInlinePlaylist(playlistText: String): String {
        val port = ensureStarted()
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = ProxyEntry.InlinePlaylist(playlistText.toByteArray(Charsets.UTF_8))
        return "http://127.0.0.1:$port/$id"
    }

    fun registerPlaylist(rawPlaylist: String, baseUrl: String, referer: String): String {
        val port = ensureStarted()
        val rewritten = rewritePlaylist(rawPlaylist, baseUrl, referer, port)
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = ProxyEntry.InlinePlaylist(rewritten.toByteArray(Charsets.UTF_8))
        return "http://127.0.0.1:$port/$id"
    }

    fun registerRemotePlaylist(url: String, referer: String): String {
        val port = ensureStarted()
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = ProxyEntry.RemotePlaylist(url, referer)
        return "http://127.0.0.1:$port/$id"
    }

    fun registerDirectMedia(url: String, referer: String, mime: String = "video/mp4", ext: String = "mp4"): String {
        val port = ensureStarted()
        val id = "media_${seq.incrementAndGet()}.$ext"
        entries[id] = ProxyEntry.RemoteSegment(url, referer, mime)
        return "http://127.0.0.1:$port/$id"
    }

    fun registerSubtitle(url: String, referer: String): String {
        val port = ensureStarted()
        val id = "sub_${seq.incrementAndGet()}.vtt"
        entries[id] = ProxyEntry.RemoteSubtitle(url, referer)
        return "http://127.0.0.1:$port/$id"
    }

    private fun registerSegment(url: String, referer: String, forceMime: String, ext: String, port: Int): String {
        val id = "seg_${seq.incrementAndGet()}.$ext"
        entries[id] = ProxyEntry.RemoteSegment(url, referer, forceMime)
        return "http://127.0.0.1:$port/$id"
    }

    /**
     * VidRift CDN ngụy trang segment fMP4 bằng đuôi giả .png / .jpeg
     * (vd: init.mp4.png, 00000.m4s.png, init.mp4.jpeg, 00001.m4s.jpeg).
     */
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

    fun rewriteUriLine(rawTagLine: String, baseUrl: String, referer: String, port: Int): String {
        val uriAttrRegex = Regex("""URI="([^"]+)"""")
        return uriAttrRegex.replace(rawTagLine) { mr ->
            val abs = resolveUrl(baseUrl, mr.groupValues[1])
            val lower = abs.substringBefore('#').substringBefore('?').lowercase()
            val proxied = when {
                rawTagLine.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    rawTagLine.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) ->
                    "http://127.0.0.1:$port/pl_${seq.incrementAndGet()}.m3u8".also { urlOut ->
                        val id = urlOut.substringAfterLast('/')
                        entries[id] = ProxyEntry.RemotePlaylist(abs, referer)
                    }
                rawTagLine.startsWith("#EXT-X-MAP", ignoreCase = true) ->
                    registerSegment(abs, referer, "video/mp4", "mp4", port)
                rawTagLine.startsWith("#EXT-X-KEY", ignoreCase = true) ->
                    registerSegment(abs, referer, "application/octet-stream", "key", port)
                lower.contains(".m3u8") ->
                    "http://127.0.0.1:$port/pl_${seq.incrementAndGet()}.m3u8".also { urlOut ->
                        val id = urlOut.substringAfterLast('/')
                        entries[id] = ProxyEntry.RemotePlaylist(abs, referer)
                    }
                else -> {
                    val (mime, ext) = detectSegMimeAndExt(abs)
                    registerSegment(abs, referer, mime, ext, port)
                }
            }
            """URI="$proxied""""
        }
    }

    fun rewritePlaylist(text: String, baseUrl: String, referer: String, port: Int): String {
        val lines = text.trimStart('\uFEFF').replace("\r\n", "\n").lines()
        val out = StringBuilder(text.length + 512)
        var nextIsVariant = false

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> out.append('\n')

                trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) -> {
                    if (trimmed.contains("URI=\"")) {
                        out.append(rewriteUriLine(trimmed, baseUrl, referer, port)).append('\n')
                    } else {
                        nextIsVariant = true
                        out.append(trimmed).append('\n')
                    }
                }

                trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    out.append(rewriteUriLine(trimmed, baseUrl, referer, port)).append('\n')
                }

                trimmed.startsWith("#") -> out.append(trimmed).append('\n')

                else -> {
                    val abs = resolveUrl(baseUrl, trimmed)
                    val clean = abs.substringBefore('#').substringBefore('?').lowercase()
                    val proxied = if (nextIsVariant || clean.endsWith(".m3u8")) {
                        nextIsVariant = false
                        val id = "pl_${seq.incrementAndGet()}.m3u8"
                        entries[id] = ProxyEntry.RemotePlaylist(abs, referer)
                        "http://127.0.0.1:$port/$id"
                    } else {
                        val (mime, ext) = detectSegMimeAndExt(abs)
                        registerSegment(abs, referer, mime, ext, port)
                    }
                    out.append(proxied).append('\n')
                }
            }
        }
        return out.toString()
    }

    fun fetchText(
        url: String,
        referer: String,
        accept: String = "*/*",
        isIframeNav: Boolean = false
    ): Pair<String, String>? {
        val origin = originOf(referer)
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Accept", accept)
            .header("Accept-Language", "en-US,en;q=0.9")
        if (referer.isNotBlank()) reqBuilder.header("Referer", referer)
        if (isIframeNav) {
            reqBuilder.header("Sec-Fetch-Dest", "iframe")
            reqBuilder.header("Sec-Fetch-Mode", "navigate")
            reqBuilder.header("Sec-Fetch-Site", "cross-site")
            reqBuilder.header("Upgrade-Insecure-Requests", "1")
        } else if (origin.isNotBlank()) {
            reqBuilder.header("Origin", origin)
        }

        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        if (!cookie.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookie)
        }

        return runCatching {
            client().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val finalUrl = resp.request.url.toString()
                val body = resp.body?.string() ?: ""
                finalUrl to body
            }
        }.getOrNull()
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
                    val fetched = fetchText(entry.url, entry.referer)
                    if (fetched == null || !fetched.second.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U")) {
                        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                    val port = ensureStarted()
                    val rewrittenBytes = rewritePlaylist(
                        fetched.second,
                        fetched.first,
                        entry.referer,
                        port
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

                is ProxyEntry.RemoteSubtitle -> {
                    val fetched = fetchText(entry.url, entry.referer, accept = "text/vtt, text/plain, */*")
                    val rawSub = fetched?.second?.trimStart('\uFEFF').orEmpty()
                    val lower = rawSub.trimStart().lowercase()
                    if (rawSub.isBlank() || lower.startsWith("<!doctype") || lower.startsWith("<html")) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                    val normalized = normalizeToWebVtt(rawSub).toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/vtt; charset=utf-8\r\n" +
                        "Content-Length: ${normalized.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(normalized)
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

    private fun normalizeToWebVtt(raw: String): String {
        val clean = raw.trimStart('\uFEFF').replace("\r\n", "\n").trimStart()
        if (clean.startsWith("WEBVTT", ignoreCase = true)) return clean
        val srtTimestamp = Regex("""(\d{2}:\d{2}:\d{2}),(\d{3})""")
        val converted = srtTimestamp.replace(clean, "$1.$2")
        return "WEBVTT\n\n$converted"
    }

    private fun detectMp4FromHead(head: ByteArray, readLen: Int): Boolean {
        if (readLen < 8) return false
        val box = String(head, 4, 4, Charsets.US_ASCII)
        return box == "ftyp" || box == "styp" || box == "moof" || box == "moov" || box == "sidx"
    }

    private fun relaySegment(
        entry: ProxyEntry.RemoteSegment,
        method: String,
        rangeHeader: String?,
        out: OutputStream
    ) {
        val origin = originOf(entry.referer).ifBlank { EMBED_ORIGIN }
        val referers = listOf(entry.referer, "$origin/", "")
            .distinct()

        for (i in referers.indices) {
            val req = Request.Builder()
                .url(entry.url)
                .apply {
                    if (method == "HEAD") head() else get()
                    header("User-Agent", BROWSER_UA)
                    header("Accept", "*/*")
                    header("Accept-Language", "en-US,en;q=0.9")
                    if (referers[i].isNotBlank()) {
                        header("Referer", referers[i])
                        originOf(referers[i]).takeIf { it.isNotBlank() }?.let { header("Origin", it) }
                    }
                    if (!rangeHeader.isNullOrBlank()) header("Range", rangeHeader)
                }
                .build()

            val resp = try {
                client().newCall(req).execute()
            } catch (_: Exception) {
                null
            } ?: continue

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

                var effectiveMime = entry.forceMime
                var headBytes = ByteArray(0)
                var headRead = 0
                val stream = body?.byteStream()

                if (method != "HEAD" && stream != null && effectiveMime == "video/mp2t" && rangeHeader.isNullOrBlank()) {
                    headBytes = ByteArray(16)
                    while (headRead < headBytes.size) {
                        val n = stream.read(headBytes, headRead, headBytes.size - headRead)
                        if (n <= 0) break
                        headRead += n
                    }
                    if (detectMp4FromHead(headBytes, headRead)) {
                        effectiveMime = "video/mp4"
                    }
                }

                val hdr = StringBuilder()
                    .append("HTTP/1.1 ").append(r.code).append(' ').append(statusText).append("\r\n")
                    .append("Content-Type: ").append(effectiveMime).append("\r\n")
                    .append("Access-Control-Allow-Origin: *\r\n")
                r.header("Content-Range")?.let { hdr.append("Content-Range: ").append(it).append("\r\n") }
                r.header("Accept-Ranges")?.let { hdr.append("Accept-Ranges: ").append(it).append("\r\n") }
                if (len >= 0) hdr.append("Content-Length: ").append(len).append("\r\n")
                hdr.append("Connection: close\r\n\r\n")

                out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                if (method != "HEAD" && stream != null) {
                    if (headRead > 0) out.write(headBytes, 0, headRead)
                    val buf = ByteArray(32 * 1024)
                    stream.use { input ->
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

class VidRiftExtractor {

    internal data class MediaRef(
        val type: String,
        val id: String,
        val season: Int? = null,
        val episode: Int? = null
    )

    private data class ServerCandidate(
        val label: String,
        val primaryUrl: String,
        val fallbackUrl: String = "",
        val forcedHeight: Int? = null
    )

    private data class SubtitleCandidate(
        val label: String,
        val lang: String,
        val url: String
    )

    private data class MasterVariant(
        val infLine: String,
        val absUrl: String,
        val height: Int?,
        val bandwidth: Long
    )

    companion object {
        @Volatile
        var appContext: Context? = null

        internal fun parseMediaRef(raw: String): MediaRef? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            Regex("""/(?:ep|embed)/(tv)/(\d+)/(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
                .find(trimmed)?.let { m ->
                    return MediaRef(
                        type = "tv",
                        id = m.groupValues[2],
                        season = m.groupValues[3].toIntOrNull() ?: 1,
                        episode = m.groupValues[4].toIntOrNull() ?: 1
                    )
                }

            Regex("""/(?:ep|embed)/(movie)/(\d+)""", RegexOption.IGNORE_CASE)
                .find(trimmed)?.let { m ->
                    return MediaRef(type = "movie", id = m.groupValues[2])
                }

            Regex("""/(tv|movie)/(\d+)(?:/(\d+)/(\d+))?""", RegexOption.IGNORE_CASE)
                .find(trimmed)?.let { m ->
                    val t = m.groupValues[1].lowercase()
                    return if (t == "tv") {
                        MediaRef(
                            type = "tv",
                            id = m.groupValues[2],
                            season = m.groupValues[3].toIntOrNull() ?: 1,
                            episode = m.groupValues[4].toIntOrNull() ?: 1
                        )
                    } else {
                        MediaRef(type = "movie", id = m.groupValues[2])
                    }
                }

            val stripped = trimmed
                .substringAfter("://", trimmed)
                .substringAfter('/', trimmed)
                .trimStart('/')
            val colonParts = stripped.split(":")
            if (colonParts.size >= 2 && (colonParts[0].equals("tv", true) || colonParts[0].equals("movie", true))) {
                val t = colonParts[0].lowercase()
                val id = colonParts[1].filter { it.isDigit() }
                if (id.isNotEmpty()) {
                    return if (t == "tv") {
                        MediaRef(
                            type = "tv",
                            id = id,
                            season = colonParts.getOrNull(2)?.toIntOrNull() ?: 1,
                            episode = colonParts.getOrNull(3)?.toIntOrNull() ?: 1
                        )
                    } else {
                        MediaRef(type = "movie", id = id)
                    }
                }
            }

            return null
        }

        private val adPatterns = listOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "googletagmanager.com", "google-analytics.com", "adsoca.com",
            "popads.net", "popcash.net", "propellerads.com", "adsterra.com",
            "adcash.com", "onclickads.net", "histats.com", "disable-devtool"
        )
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val ref = parseMediaRef(data) ?: return@withContext false
        val embedUrl = if (ref.type == "tv") {
            "$EMBED_ORIGIN/embed/tv/${ref.id}/${ref.season ?: 1}/${ref.episode ?: 1}"
        } else {
            "$EMBED_ORIGIN/embed/movie/${ref.id}"
        }

        val safeCallback: (ExtractorLink) -> Unit = { link ->
            synchronized(callback) {
                callback.invoke(link)
            }
        }

        coroutineScope {
            val extSubsJob = async(Dispatchers.IO) {
                try {
                    VidRiftSubtitles.collectExternalSubtitles(
                        ctx = appContext ?: VidRiftSubtitleStore.getAppContext(),
                        isTv = ref.type == "tv",
                        tmdbId = ref.id,
                        season = ref.season,
                        episode = ref.episode
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Log.d(TAG, "External subs error: ${ex.message}")
                    emptyList()
                }
            }

            val pageResult = VidRiftLocalProxy.fetchText(
                url = embedUrl,
                referer = PARENT_REFERER,
                accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                isIframeNav = true
            )

            var emittedStreams = 0
            val seenSubUrls = Collections.synchronizedSet(HashSet<String>())

            if (pageResult != null && pageResult.second.isNotBlank()) {
                val (finalEmbedUrl, html) = pageResult
                val embedMeta = extractJsonObjectVar(html, "embedMeta")
                val subTracksArr = extractJsonArrayVar(html, "subtitleTracks")

                val subs = collectAllSubtitles(subTracksArr, embedMeta, finalEmbedUrl)
                emitSubtitles(subs, finalEmbedUrl, seenSubUrls, subtitleCallback)

                val servers = collectServerCandidates(embedMeta, finalEmbedUrl)
                emittedStreams += servers.map { srv ->
                    async(Dispatchers.IO) {
                        extractServerStreams(srv, finalEmbedUrl, safeCallback)
                    }
                }.awaitAll().sum()
            }

            // Fallback WebView iframe nếu embedMeta rỗng hoặc cần giải Cloudflare jsd /api/source
            if (emittedStreams == 0) {
                Log.d(TAG, "Direct extraction yielded 0 streams for $embedUrl, launching iframe WebView fallback")
                val sniffed = sniffViaIframeWebView(embedUrl)
                if (sniffed != null) {
                    val extraSubs = sniffed.subUrls.map { u ->
                        SubtitleCandidate(
                            label = if (u.contains("/vi", ignoreCase = true)) "Vietnamese" else "Subtitle",
                            lang = "",
                            url = u
                        )
                    }
                    emitSubtitles(extraSubs, embedUrl, seenSubUrls, subtitleCallback)
                    for (masterUrl in sniffed.streamUrls) {
                        emittedStreams += extractServerStreams(
                            ServerCandidate("VidRift WebView", masterUrl),
                            embedUrl,
                            safeCallback
                        )
                    }
                }
            }

            extSubsJob.await().forEach { sub ->
                subtitleCallback.invoke(sub)
            }
            emittedStreams > 0
        }
    }

    private fun extractAssignedLiteral(html: String, varName: String, openChar: Char, closeChar: Char): String? {
        val decl = Regex("""\bvar\s+$varName\s*=""").find(html) ?: return null
        var i = decl.range.last + 1
        while (i < html.length && html[i] != openChar) i++
        if (i >= html.length) return null

        var depth = 0
        var inString = false
        var stringQuote = '"'
        var escaped = false
        val start = i

        while (i < html.length) {
            val ch = html[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == stringQuote) {
                    inString = false
                }
            } else {
                when (ch) {
                    '"', '\'' -> {
                        inString = true
                        stringQuote = ch
                    }
                    openChar -> depth++
                    closeChar -> {
                        depth--
                        if (depth == 0) {
                            return html.substring(start, i + 1)
                        }
                    }
                }
            }
            i++
        }
        return null
    }

    private fun extractJsonObjectVar(html: String, varName: String): JSONObject? {
        val raw = extractAssignedLiteral(html, varName, '{', '}') ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun extractJsonArrayVar(html: String, varName: String): JSONArray? {
        val raw = extractAssignedLiteral(html, varName, '[', ']') ?: return null
        return runCatching { JSONArray(raw) }.getOrNull()
    }

    private suspend fun collectAllSubtitles(
        subTracksArr: JSONArray?,
        embedMeta: JSONObject?,
        finalEmbedUrl: String
    ): List<SubtitleCandidate> {
        val list = mutableListOf<SubtitleCandidate>()

        fun appendFromJsonArray(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawUrl = obj.optString("url", "").trim()
                if (rawUrl.isEmpty()) continue
                val absUrl = VidRiftLocalProxy.resolveUrl(finalEmbedUrl, rawUrl)
                val label = obj.optString("label", "").trim().ifBlank {
                    obj.optString("lang", "").trim().uppercase().ifBlank { "Subtitle" }
                }
                val lang = obj.optString("lang", "").trim()
                list.add(SubtitleCandidate(label, lang, absUrl))
            }
        }

        appendFromJsonArray(subTracksArr)
        appendFromJsonArray(embedMeta?.optJSONArray("bigbangSubtitles"))

        val orionArr = embedMeta?.optJSONArray("orionStreams")
        if (orionArr != null && orionArr.length() > 0) {
            val orionSubs = coroutineScope {
                (0 until orionArr.length()).map { idx ->
                    async(Dispatchers.IO) {
                        val subListRel = orionArr.optJSONObject(idx)?.optString("subtitleListUrl", "")?.trim().orEmpty()
                        if (subListRel.isEmpty()) return@async emptyList<SubtitleCandidate>()
                        val subListUrl = VidRiftLocalProxy.resolveUrl(finalEmbedUrl, subListRel)
                        val fetched = VidRiftLocalProxy.fetchText(subListUrl, finalEmbedUrl) ?: return@async emptyList()
                        val tracks = runCatching { JSONObject(fetched.second).optJSONArray("tracks") }.getOrNull()
                            ?: return@async emptyList()
                        val out = mutableListOf<SubtitleCandidate>()
                        for (ti in 0 until tracks.length()) {
                            val t = tracks.optJSONObject(ti) ?: continue
                            val u = t.optString("url", "").trim()
                            if (u.isEmpty()) continue
                            out.add(
                                SubtitleCandidate(
                                    label = t.optString("label", "").trim().ifBlank { "Orion Sub" },
                                    lang = t.optString("lang", "").trim(),
                                    url = VidRiftLocalProxy.resolveUrl(finalEmbedUrl, u)
                                )
                            )
                        }
                        out
                    }
                }.awaitAll().flatten()
            }
            list.addAll(orionSubs)
        }

        return list
    }

    private fun isVietnameseSub(sub: SubtitleCandidate): Boolean {
        val l = sub.lang.lowercase()
        val n = sub.label.lowercase()
        return l == "vi" || l == "vie" ||
            n.contains("vietnam") || n.contains("tiếng việt") || n.contains("tieng viet") ||
            n.startsWith("vi ") || n.contains("[vi]")
    }

    private fun isEnglishSub(sub: SubtitleCandidate): Boolean {
        val l = sub.lang.lowercase()
        val n = sub.label.lowercase()
        return l == "en" || l == "eng" || n.contains("english")
    }

    private fun emitSubtitles(
        candidates: List<SubtitleCandidate>,
        referer: String,
        seenUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val deduped = candidates.filter { it.url.isNotBlank() && seenUrls.add(it.url) }
        val viList = deduped.filter { isVietnameseSub(it) }
        val enList = deduped.filter { !isVietnameseSub(it) && isEnglishSub(it) }.take(4)
        val otherPerLang = linkedMapOf<String, SubtitleCandidate>()
        for (item in deduped) {
            if (isVietnameseSub(item) || isEnglishSub(item)) continue
            val key = item.lang.lowercase().ifBlank { item.label.substringBefore(' ').lowercase() }
            if (!otherPerLang.containsKey(key)) {
                otherPerLang[key] = item
            }
        }

        val ordered = (viList + enList + otherPerLang.values.take(35))
        for (sub in ordered) {
            val cleanLabel = if (isVietnameseSub(sub) && !sub.label.contains("Tiếng Việt", ignoreCase = true)) {
                "Tiếng Việt (${sub.label})"
            } else {
                sub.label
            }
            val proxiedSub = VidRiftLocalProxy.registerSubtitle(sub.url, referer)
            subtitleCallback.invoke(SubtitleFile(cleanLabel, proxiedSub))
        }
    }

    private fun collectServerCandidates(embedMeta: JSONObject?, finalEmbedUrl: String): List<ServerCandidate> {
        if (embedMeta == null) return emptyList()
        val out = mutableListOf<ServerCandidate>()
        val seenPrimary = HashSet<String>()

        fun addIfPresent(label: String, rawPrimary: String?, rawFallback: String? = null, forcedHeight: Int? = null) {
            val p = rawPrimary?.trim().orEmpty()
            if (p.isEmpty() || p == "null") return
            val absPrimary = VidRiftLocalProxy.resolveUrl(finalEmbedUrl, p)
            if (!seenPrimary.add(absPrimary)) return
            val f = rawFallback?.trim().orEmpty()
            val absFallback = if (f.isNotEmpty() && f != "null") VidRiftLocalProxy.resolveUrl(finalEmbedUrl, f) else ""
            out.add(ServerCandidate(label, absPrimary, absFallback, forcedHeight))
        }

        addIfPresent(
            "VidRift BigBang",
            embedMeta.optString("bigbangUrl", ""),
            embedMeta.optString("bigbangFallback", "")
        )
        addIfPresent("VidRift Evion", embedMeta.optString("evionUrl", ""))
        addIfPresent("VidRift Vexon", embedMeta.optString("vexonUrl", ""))
        addIfPresent("VidRift Selfhost", embedMeta.optString("selfhostUrl", ""))

        val orionArr = embedMeta.optJSONArray("orionStreams")
        if (orionArr != null) {
            for (i in 0 until orionArr.length()) {
                val obj = orionArr.optJSONObject(i) ?: continue
                val streamUrl = obj.optString("url", "").trim()
                val proxyUrl = obj.optString("proxyUrl", "").trim()
                val primary = streamUrl.ifBlank { proxyUrl }
                val fallback = if (streamUrl.isNotBlank() && proxyUrl.isNotBlank() && proxyUrl != streamUrl) proxyUrl else ""
                val rawName = obj.optString("name", "").trim()
                    .ifBlank { obj.optString("provider", "").trim() }
                    .ifBlank { "Orion ${i + 1}" }
                val serverLabel = if (rawName.startsWith("VidRift", ignoreCase = true)) rawName else "VidRift $rawName"
                val rungs = obj.optJSONArray("rungs")
                var maxRungHeight: Int? = null
                if (rungs != null) {
                    for (ri in 0 until rungs.length()) {
                        val h = rungs.optJSONObject(ri)?.optInt("height", 0) ?: 0
                        if (h > (maxRungHeight ?: 0)) maxRungHeight = h
                    }
                }
                addIfPresent(serverLabel, primary, fallback, maxRungHeight)
            }
        }

        return out
    }

    private fun parseResolutionFromInfOrUrl(infLine: String, url: String): Int? {
        val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(infLine)
        val width = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val height = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
        if (width != null && width > 0) {
            when {
                width >= 3800 -> return 2160
                width >= 2500 -> return 1440
                width >= 1900 -> return 1080
                width >= 1200 -> return 720
                width >= 800 -> return 480
                width >= 600 -> return 360
            }
        }
        if (height != null && height > 0) return height
        return Regex("""(?:_v|_)(\d{3,4})p?(?:[._/?]|$)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun qualityFromHeight(height: Int?): Int = when {
        height == null || height <= 0 -> Qualities.Unknown.value
        height >= 2000 -> Qualities.P2160.value
        height >= 1400 -> Qualities.P1440.value
        height >= 1000 -> Qualities.P1080.value
        height >= 700 -> Qualities.P720.value
        height >= 450 -> Qualities.P480.value
        height >= 340 -> Qualities.P360.value
        else -> Qualities.P240.value
    }

    private fun formatBitrate(bps: Long): String = when {
        bps >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fMbps", bps / 1_000_000.0)
        bps >= 1_000L -> "${bps / 1_000L}kbps"
        else -> ""
    }

    private fun formatQualityLabel(height: Int): String = when {
        height >= 2160 -> "2160p (4K)"
        else -> "${height}p"
    }

    private suspend fun extractServerStreams(
        server: ServerCandidate,
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val urlsToTry = listOf(server.primaryUrl, server.fallbackUrl).filter { it.isNotBlank() }.distinct()
        for (targetUrl in urlsToTry) {
            try {
                val lowerNoQuery = targetUrl.substringBefore('#').substringBefore('?').lowercase()
                if (lowerNoQuery.endsWith(".mp4") || lowerNoQuery.endsWith(".mkv") || lowerNoQuery.endsWith(".webm")) {
                    val proxied = VidRiftLocalProxy.registerDirectMedia(targetUrl, embedUrl)
                    val q = qualityFromHeight(server.forcedHeight)
                    val qText = server.forcedHeight?.let { " · ${formatQualityLabel(it)}" } ?: ""
                    callback.invoke(
                        newExtractorLink(
                            source = "VidRift",
                            name = "${server.label}$qText",
                            url = proxied,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = ""
                            this.quality = q
                        }
                    )
                    return 1
                }

                val fetched = VidRiftLocalProxy.fetchText(targetUrl, embedUrl) ?: continue
                val (resolvedUrl, rawText) = fetched
                val cleanText = rawText.trimStart('\uFEFF').replace("\r\n", "\n")
                if (!cleanText.trimStart().startsWith("#EXTM3U")) continue

                val isMaster = cleanText.contains("#EXT-X-STREAM-INF", ignoreCase = true)
                if (!isMaster) {
                    val proxied = VidRiftLocalProxy.registerPlaylist(cleanText, resolvedUrl, embedUrl)
                    val inferredH = server.forcedHeight ?: parseResolutionFromInfOrUrl("", resolvedUrl)
                    val qText = inferredH?.let { " · ${formatQualityLabel(it)}" } ?: ""
                    callback.invoke(
                        newExtractorLink(
                            source = "VidRift",
                            name = "${server.label}$qText",
                            url = proxied,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = ""
                            this.quality = qualityFromHeight(inferredH)
                        }
                    )
                    return 1
                }

                val lines = cleanText.lines()
                val headerTags = mutableListOf<String>()
                val mediaLines = mutableListOf<String>()
                val rawVariants = mutableListOf<MasterVariant>()

                var i = 0
                while (i < lines.size) {
                    val line = lines[i].trim()
                    when {
                        line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) -> {
                            val nextUri = lines.drop(i + 1)
                                .firstOrNull { it.isNotBlank() && !it.trimStart().startsWith("#") }
                                ?.trim()
                            if (nextUri != null) {
                                val absVar = VidRiftLocalProxy.resolveUrl(resolvedUrl, nextUri)
                                val h = parseResolutionFromInfOrUrl(line, absVar)
                                val bw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                                    .find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                                rawVariants.add(MasterVariant(line, absVar, h, bw))
                            }
                            while (i + 1 < lines.size && lines[i + 1].trim().startsWith("#")) i++
                            i++
                        }
                        line.startsWith("#EXT-X-MEDIA", ignoreCase = true) -> {
                            mediaLines.add(line)
                        }
                        line.startsWith("#EXTM3U") ||
                            line.startsWith("#EXT-X-VERSION") ||
                            line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") ||
                            line.startsWith("#EXT-X-START") -> {
                            headerTags.add(line)
                        }
                    }
                    i++
                }

                if (rawVariants.isEmpty()) continue

                // Kiểm tra nhanh variant đầu tiên còn sống trước khi phát hành toàn bộ chất lượng của server này
                val firstProbe = VidRiftLocalProxy.fetchText(rawVariants.first().absUrl, embedUrl)
                if (firstProbe == null || !firstProbe.second.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U")) {
                    continue
                }

                val sortedVariants = rawVariants
                    .sortedWith(compareByDescending<MasterVariant> { it.height ?: 0 }.thenByDescending { it.bandwidth })
                val distinctVariants = mutableListOf<MasterVariant>()
                val seenUrls = HashSet<String>()
                for (v in sortedVariants) {
                    if (seenUrls.add(v.absUrl)) {
                        distinctVariants.add(v)
                    }
                }

                val baseLabelCounts = distinctVariants.groupingBy { v ->
                    v.height?.let(::formatQualityLabel) ?: ""
                }.eachCount()

                val port = VidRiftLocalProxy.ensureStarted()
                val rewrittenMediaLines = mediaLines.map { m ->
                    VidRiftLocalProxy.rewriteUriLine(m, resolvedUrl, embedUrl, port)
                }

                var emittedCount = 0
                if (distinctVariants.size > 1) {
                    for (v in distinctVariants) {
                        val proxiedVar = VidRiftLocalProxy.registerRemotePlaylist(v.absUrl, embedUrl)
                        val singleMaster = buildString {
                            if (headerTags.none { it.startsWith("#EXTM3U") }) append("#EXTM3U\n")
                            headerTags.forEach { append(it).append('\n') }
                            rewrittenMediaLines.forEach { append(it).append('\n') }
                            append(v.infLine).append('\n')
                            append(proxiedVar).append('\n')
                        }
                        val singleMasterUrl = VidRiftLocalProxy.registerInlinePlaylist(singleMaster)
                        val baseQ = v.height?.let(::formatQualityLabel) ?: ""
                        val br = formatBitrate(v.bandwidth)
                        val qLabel = when {
                            baseQ.isNotEmpty() && (baseLabelCounts[baseQ] ?: 0) > 1 && br.isNotEmpty() -> "$baseQ · $br"
                            baseQ.isNotEmpty() -> baseQ
                            br.isNotEmpty() -> br
                            else -> "Stream"
                        }
                        callback.invoke(
                            newExtractorLink(
                                source = "VidRift",
                                name = "${server.label} · $qLabel",
                                url = singleMasterUrl,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = ""
                                this.quality = qualityFromHeight(v.height)
                            }
                        )
                        emittedCount++
                    }
                }

                // Master Playlist đầy đủ (Auto ABR hoặc chất lượng duy nhất)
                val fullMasterUrl = VidRiftLocalProxy.registerPlaylist(cleanText, resolvedUrl, embedUrl)
                val bestHeight = distinctVariants.firstOrNull()?.height ?: server.forcedHeight
                val autoSuffix = if (distinctVariants.size > 1) {
                    "Auto"
                } else {
                    bestHeight?.let(::formatQualityLabel) ?: "HLS"
                }
                callback.invoke(
                    newExtractorLink(
                        source = "VidRift",
                        name = "${server.label} · $autoSuffix",
                        url = fullMasterUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = ""
                        this.quality = if (distinctVariants.size > 1) Qualities.Unknown.value else qualityFromHeight(bestHeight)
                    }
                )
                emittedCount++

                return emittedCount
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return 0
    }

    private data class WebViewSniffOutcome(
        val streamUrls: List<String>,
        val subUrls: List<String>
    )

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffViaIframeWebView(embedUrl: String): WebViewSniffOutcome? {
        val ctx = appContext ?: return null
        return suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val wv = WebView(ctx)
                val finished = AtomicBoolean(false)
                val capturedStreams = Collections.synchronizedList(mutableListOf<String>())
                val capturedSubs = Collections.synchronizedList(mutableListOf<String>())

                fun finish() {
                    if (finished.compareAndSet(false, true)) {
                        Handler(Looper.getMainLooper()).post {
                            runCatching {
                                wv.stopLoading()
                                wv.destroy()
                            }
                        }
                        if (!cont.isCompleted) {
                            val streams = synchronized(capturedStreams) { capturedStreams.distinct() }
                            val subs = synchronized(capturedSubs) { capturedSubs.distinct() }
                            cont.resume(if (streams.isNotEmpty()) WebViewSniffOutcome(streams, subs) else null)
                        }
                    }
                }

                val settings = wv.settings
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                settings.userAgentString = BROWSER_UA
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val u = request?.url?.toString().orEmpty()
                        val lower = u.lowercase()
                        if (adPatterns.any { lower.contains(it) }) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        val pathOnly = lower.substringBefore('?').substringBefore('#')
                        val fileName = pathOnly.substringAfterLast('/')
                        if ((pathOnly.endsWith(".m3u8") || pathOnly.endsWith(".mp4")) &&
                            !fileName.startsWith("audio_") &&
                            !fileName.startsWith("subtitles_") &&
                            !fileName.startsWith("video_") &&
                            fileName != "a1.m3u8" &&
                            fileName != "a0.m3u8" &&
                            fileName != "v0.m3u8" &&
                            !lower.contains("blank")
                        ) {
                            synchronized(capturedStreams) {
                                if (!capturedStreams.contains(u)) capturedStreams.add(u)
                            }
                            Handler(Looper.getMainLooper()).postDelayed({ finish() }, 2000)
                        } else if (pathOnly.endsWith(".vtt") || lower.contains("/api/subtitles/")) {
                            synchronized(capturedSubs) {
                                if (!capturedSubs.contains(u)) capturedSubs.add(u)
                            }
                        }
                        return null
                    }
                }

                val escaped = embedUrl.replace("\"", "&quot;")
                val wrapperHtml = """
                    <!DOCTYPE html>
                    <html>
                    <head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
                    <body style="margin:0;padding:0;background:#000;">
                    <iframe src="$escaped" allow="autoplay; fullscreen; encrypted-media" style="border:0;width:100vw;height:100vh;"></iframe>
                    </body>
                    </html>
                """.trimIndent()
                wv.loadDataWithBaseURL(PARENT_REFERER, wrapperHtml, "text/html", "UTF-8", null)
                val timeoutRunnable = Runnable { finish() }
                Handler(Looper.getMainLooper()).postDelayed(timeoutRunnable, 22000)
                cont.invokeOnCancellation {
                    Handler(Looper.getMainLooper()).post {
                        Handler(Looper.getMainLooper()).removeCallbacks(timeoutRunnable)
                        if (finished.compareAndSet(false, true)) {
                            runCatching {
                                wv.stopLoading()
                                wv.destroy()
                            }
                        }
                    }
                }
            }
        }
    }
}
