package com.lagradost

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class EmbedMasterExtractor {

    internal data class MediaRef(
        val type: String,
        val tmdbId: Int,
        val season: Int?,
        val episode: Int?,
        val directImdbId: String? = null
    )

    private data class ProbeOutcome(
        val linkType: ExtractorLinkType?,
        val statusCode: Int,
        val workingHeaders: Map<String, String>,
        val finalUrl: String = "",
        val manifestBytes: ByteArray = ByteArray(0)
    )

    private data class VerifiedSniffResult(
        val url: String,
        val finalUrl: String,
        val linkType: ExtractorLinkType,
        val statusCode: Int,
        val workingHeaders: Map<String, String>,
        val effectiveUa: String,
        val manifestBytes: ByteArray,
        val subs: List<String>
    )

    private data class SniffAttempt(
        val result: VerifiedSniffResult? = null,
        val cancelledByUser: Boolean = false
    )

    companion object {
        @Volatile
        var appContext: Context? = null

        const val MAIN_URL = "https://embedmaster.com"
        const val EMBED_BASE_URL = "https://embedmaster.link"
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        private val imdbCache = ConcurrentHashMap<Int, String>()

        private val tmdbHosts = listOf(
            "https://tmdb-proxy.silentmist3590.workers.dev/3",
            "https://api.tmdb.org/3",
            "https://api.themoviedb.org/3"
        )
        private val tmdbKeys = listOf(
            "c3d997893bf55c01f39f821b53781547",
            "439c478a771f35c05022f9feabcca01c",
            "8476a7ab80ad76f0936744df0430e67c"
        )

        private val blockedWebViewDomains = listOf(
            "/ads/open-evasion.js", "/ads/bf/", "/ads/go.php", "/ads/tag.php",
            "1xbet-official.wiki", "afders.org", "adsco.re", "adsoca.com", "aff.adsoca.com",
            "llvpn.com", "antiadblocksystems.com",
            "d3cod80thn7qnd.cloudfront.net", "kgkjwsubad.com", "ijysugjcq.com", "nzsmartfl.com",
            "effectivecpmnetwork.com", "benchform.org", "apiguinee.org", "static.nresystems.com",
            "anemonytahua.com", "yxnjqmjye2e7778pio1.rest", "3hxoppqji4etwm1r4.cfd",
            "secutorlunts.cfd", "googletagmanager.com", "google-analytics.com",
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "popads.net", "onclickads.net", "propellerads.com", "popcash.net",
            "adsterra.com", "adcash.com", "rtmark.net", "histats.com",
            "acscdn.com", "disable-devtool"
        )

        private val httpClient: OkHttpClient by lazy {
            app.baseClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(18, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        fun cacheImdbId(tmdbId: Int, imdbId: String) {
            if (tmdbId > 0 && imdbId.startsWith("tt", ignoreCase = true)) {
                imdbCache[tmdbId] = imdbId
            }
        }

        internal fun parseRef(input: String): MediaRef? {
            val clean = input.trim().trimEnd('/')

            Regex("""embedmaster:(movie|tv):(\d+)(?::(\d+):(\d+))?""", RegexOption.IGNORE_CASE)
                .find(clean)?.let { m ->
                    val id = m.groupValues[2].toIntOrNull() ?: return null
                    return MediaRef(
                        type = m.groupValues[1].lowercase(),
                        tmdbId = id,
                        season = m.groupValues[3].toIntOrNull(),
                        episode = m.groupValues[4].toIntOrNull()
                    )
                }

            Regex("""(?:^|/)(?:embed/)?(movie|tv)/(tt\d+|\d+)(?:/(\d+)/(\d+))?""", RegexOption.IGNORE_CASE)
                .find(clean)?.let { m ->
                    val rawId = m.groupValues[2]
                    val tmdbId = if (rawId.startsWith("tt", ignoreCase = true)) 0 else (rawId.toIntOrNull() ?: return null)
                    val imdbId = if (rawId.startsWith("tt", ignoreCase = true)) rawId else null
                    return MediaRef(
                        type = m.groupValues[1].lowercase(),
                        tmdbId = tmdbId,
                        season = m.groupValues[3].toIntOrNull(),
                        episode = m.groupValues[4].toIntOrNull(),
                        directImdbId = imdbId
                    )
                }

            if (clean.startsWith("{")) {
                return runCatching {
                    val j = JSONObject(clean)
                    val id = j.optInt("id", j.optString("tmdbid", "").toIntOrNull() ?: 0)
                    val imdb = j.optString("imdb_id", "").takeIf { it.startsWith("tt", ignoreCase = true) }
                    if (id <= 0 && imdb == null) null
                    else MediaRef(
                        type = if (j.optString("type") == "tv") "tv" else "movie",
                        tmdbId = id,
                        season = j.optInt("s", 0).takeIf { it > 0 },
                        episode = j.optInt("e", 0).takeIf { it > 0 },
                        directImdbId = imdb
                    )
                }.getOrNull()
            }

            clean.toIntOrNull()?.takeIf { it > 0 }?.let { id ->
                return MediaRef(type = "movie", tmdbId = id, season = null, episode = null)
            }
            return null
        }
    }

    private fun resolveAppContext(): Context? {
        appContext?.let { return it }
        runCatching { EmbedMasterSubtitleStore.getAppContext() }.getOrNull()?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    private suspend fun fetchImdbIdFromTmdb(type: String, tmdbId: Int): String {
        if (tmdbId <= 0) return ""
        for (host in tmdbHosts) {
            for (apiKey in tmdbKeys) {
                val res = runCatching {
                    app.get(
                        "$host/$type/$tmdbId?append_to_response=external_ids&api_key=$apiKey",
                        headers = mapOf("User-Agent" to UA, "Accept" to "application/json"),
                        timeout = 8L
                    ).text
                }.getOrNull() ?: continue
                val json = runCatching { JSONObject(res) }.getOrNull() ?: continue
                if (json.has("status_code")) continue
                val imdbId = json.optString("imdb_id", "").ifBlank {
                    json.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
                }
                if (imdbId.startsWith("tt", ignoreCase = true)) {
                    imdbCache[tmdbId] = imdbId
                    return imdbId
                }
            }
        }
        return ""
    }

    private object EmbedMasterLocalProxy {
        private const val MAX_HEADERS = 32
        private const val MAX_STREAM_IN_MEMORY = 2_621_440L
        private const val PLAYLIST_CACHE_TTL_MS = 18_000L
        private const val VOD_PLAYLIST_CACHE_TTL_MS = 300_000L
        private const val MAX_PLAYLIST_CACHE_SIZE = 32

        @Volatile
        private var server: ServerSocket? = null
        @Volatile
        private var pool: ExecutorService? = null
        @Volatile
        var clients: List<OkHttpClient> = emptyList()
        @Volatile
        var ua: String = ""
        @Volatile
        var defaultReferer: String = "$EMBED_BASE_URL/"

        private val headerCounter = AtomicInteger(0)
        private val headerStore = object : LinkedHashMap<String, Map<String, String>>(MAX_HEADERS + 4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean =
                size > MAX_HEADERS
        }

        private data class CachedPlaylist(
            val ts: Long,
            val ttlMs: Long,
            val finalUrl: String,
            val bytes: ByteArray
        )

        private val playlistCache = object : LinkedHashMap<String, CachedPlaylist>(36, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlaylist>?): Boolean =
                size > MAX_PLAYLIST_CACHE_SIZE
        }

        private val hostWinningMode = ConcurrentHashMap<String, Int>()
        private val loggedErrKeys = Collections.synchronizedSet(LinkedHashSet<String>())

        fun clearRuntimeLogs() {
            loggedErrKeys.clear()
            hostWinningMode.clear()
        }

        fun ensureClients(primary: OkHttpClient) {
            if (clients.isNotEmpty()) return
            val streamingMain = primary.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            val http11Fallback = primary.newBuilder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            clients = listOf(streamingMain, http11Fallback)
        }

        fun seedPlaylist(requestUrl: String, finalUrl: String, bytes: ByteArray) {
            if (bytes.isEmpty() || bytes.size > 2_097_152) return
            val txt = stripBomAndLeading(String(bytes, Charsets.UTF_8))
            if (!txt.startsWith("#EXTM3U") && !txt.contains("<MPD", ignoreCase = true)) return
            val isStaticOrVod = txt.contains("#EXT-X-STREAM-INF", true) ||
                txt.contains("#EXT-X-ENDLIST", true) ||
                txt.contains("<MPD", true)
            val ttl = if (isStaticOrVod) VOD_PLAYLIST_CACHE_TTL_MS else PLAYLIST_CACHE_TTL_MS
            val cleanReq = requestUrl.substringBefore('#')
            val cleanFin = finalUrl.substringBefore('#').ifBlank { cleanReq }
            val entry = CachedPlaylist(System.currentTimeMillis(), ttl, cleanFin, bytes)
            synchronized(playlistCache) {
                playlistCache[cleanReq] = entry
                if (cleanFin != cleanReq) {
                    playlistCache[cleanFin] = entry
                }
            }
        }

        private fun logProxyFail(tag: String, code: Int, url: String, detail: String = "") {
            val key = "$tag:$code:${url.take(96)}"
            if (loggedErrKeys.size < 8 && loggedErrKeys.add(key)) {
                val extra = if (detail.isNotBlank()) " ($detail)" else ""
                EmbedMasterLog.logAndCopy("ProxyErr", "$tag HTTP $code$extra -> ${url.take(120)}")
            }
        }

        fun ensureStarted(): Int = synchronized(this) {
            server?.let { if (!it.isClosed) return it.localPort }
            return runCatching {
                val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
                val exec = Executors.newFixedThreadPool(6) { r ->
                    Thread(r, "EmbedMaster-LocalProxy").apply { isDaemon = true }
                }
                server = s
                pool = exec
                Thread {
                    while (!s.isClosed) {
                        try {
                            val c = s.accept()
                            exec.execute { handle(c) }
                        } catch (_: Throwable) {
                            if (s.isClosed) break
                        }
                    }
                }.apply {
                    name = "EmbedMaster-ProxyAccept"
                    isDaemon = true
                    start()
                }
                s.localPort
            }.getOrDefault(-1)
        }

        fun registerHeaders(headers: Map<String, String>): String {
            val key = "h${headerCounter.incrementAndGet()}"
            synchronized(headerStore) {
                headerStore[key] = headers.toMap()
            }
            return key
        }

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        private fun isPlaylistUrl(u: String): Boolean {
            val lower = u.substringBefore('?').substringBefore('#').lowercase()
            return lower.endsWith(".m3u8") ||
                lower.endsWith("master.txt") ||
                lower.endsWith("playlist.txt") ||
                lower.contains("chunklist")
        }

        fun wrap(
            url: String,
            playlist: Boolean = isPlaylistUrl(url),
            ref: String = defaultReferer,
            hk: String = "",
            raw: Boolean = false
        ): String {
            val p = ensureStarted()
            if (p <= 0) return url
            val cleanUrl = url.substringBefore('#')
            val hkPart = if (hk.isNotBlank()) "&hk=${enc(hk)}" else ""
            val rawPart = if (raw) "&raw=1" else ""
            return "http://127.0.0.1:$p/" + (if (playlist) "p.m3u8" else "seg") + "?u=" + enc(cleanUrl) + "&r=" + enc(ref) + hkPart + rawPart
        }

        fun wrapDash(url: String, ref: String = defaultReferer, hk: String = ""): String {
            val p = ensureStarted()
            if (p <= 0) return url
            val cleanUrl = url.substringBefore('#')
            val hkPart = if (hk.isNotBlank()) "&hk=${enc(hk)}" else ""
            return "http://127.0.0.1:$p/p.mpd?u=" + enc(cleanUrl) + "&r=" + enc(ref) + hkPart
        }

        private fun abs(base: String, u: String): String {
            val cleanBase = base.substringBefore('#')
            val clean = u.trim().replace("\\/", "/").replace(" ", "%20")
            if (clean.startsWith("http", ignoreCase = true)) return clean
            if (clean.startsWith("//")) return "https:$clean"
            val resolved = runCatching { URI(cleanBase).resolve(clean).toString() }.getOrNull()
            if (!resolved.isNullOrBlank() && resolved.startsWith("http", ignoreCase = true)) return resolved
            val origin = Regex("""^(https?://[^/]+)""").find(cleanBase)?.groupValues?.getOrNull(1) ?: return clean
            return if (clean.startsWith("/")) origin + clean else cleanBase.substringBeforeLast('/') + "/" + clean
        }

        private fun stripBomAndLeading(s: String): String =
            s.removePrefix("\uFEFF").trimStart()

        private fun rewriteM3u8(text: String, base: String, ref: String, hk: String): String {
            val lines = text.removePrefix("\uFEFF").replace("\r\n", "\n").lines()
            val out = ArrayList<String>(lines.size)
            var nextIsPlaylist = false
            var nextIsSegment = false
            for (l in lines) {
                if (l.isBlank()) {
                    out.add(l)
                    continue
                }
                if (l.startsWith("#")) {
                    val isMediaPl = l.startsWith("#EXT-X-MEDIA", true) || l.startsWith("#EXT-X-I-FRAME-STREAM-INF", true)
                    val isRawBin = l.startsWith("#EXT-X-KEY", true) || l.startsWith("#EXT-X-MAP", true)
                    val rewrittenLine = Regex("""URI=["']([^"']+)["']""").replace(l) { m ->
                        val target = abs(base, m.groupValues[1])
                        val pl = if (isRawBin) false else (isMediaPl || isPlaylistUrl(target))
                        "URI=\"" + wrap(target, pl, ref, hk, raw = isRawBin) + "\""
                    }
                    out.add(rewrittenLine)
                    if (l.startsWith("#EXT-X-STREAM-INF", true)) {
                        nextIsPlaylist = true
                        nextIsSegment = false
                    } else if (l.startsWith("#EXTINF", true)) {
                        nextIsSegment = true
                        nextIsPlaylist = false
                    }
                } else {
                    val target = abs(base, l.trim())
                    val pl = if (nextIsSegment) target.contains(".m3u8", true) else (nextIsPlaylist || isPlaylistUrl(target))
                    nextIsPlaylist = false
                    nextIsSegment = false
                    out.add(wrap(target, pl, ref, hk))
                }
            }
            return out.joinToString("\n")
        }

        private fun rewriteMpd(xml: String, finalUrl: String): String {
            val cleanXml = xml.removePrefix("\uFEFF")
            val baseRe = Regex("""(<BaseURL[^>]*>)([^<]+)(</BaseURL>)""", RegexOption.IGNORE_CASE)
            return baseRe.replace(cleanXml) { m ->
                val absBase = abs(finalUrl, m.groupValues[2].trim())
                "${m.groupValues[1]}$absBase${m.groupValues[3]}"
            }
        }

        private fun params(raw: String): Map<String, String> =
            raw.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
                it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
            }

        private fun isMp4Box(b: ByteArray): Boolean {
            if (b.size < 8) return false
            val box = String(b, 4, 4, Charsets.ISO_8859_1)
            return box == "ftyp" || box == "moof" || box == "styp" || box == "sidx" || box == "free"
        }

        private fun tsOffset(b: ByteArray): Int {
            if (b.size < 188 || isMp4Box(b)) return -1
            if (b[0] == 0x47.toByte() && (b.size % 188 == 0 || (b.size > 188 && b[188] == 0x47.toByte()))) return 0
            if (b.size < 377) return -1
            val isPngHeader = b.size >= 4 &&
                b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
            val start = if (isPngHeader) 8 else 0
            val lim = minOf(b.size - 376, 8192)
            for (i in start until lim) {
                if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) return i
            }
            return -1
        }

        private fun isDisallowedBrowserHeader(name: String): Boolean {
            val low = name.lowercase()
            return low == "accept-encoding" ||
                low == "host" ||
                low == "connection" ||
                low == "content-length" ||
                low == "range" ||
                low == "if-modified-since" ||
                low == "if-none-match" ||
                low == "x-requested-with" ||
                low == "upgrade-insecure-requests" ||
                low.startsWith("sec-fetch-") ||
                low.startsWith("sec-ch-ua")
        }

        private fun hostOf(url: String): String =
            runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")

        private fun buildSanitizedHeaders(
            url: String,
            stored: Map<String, String>?,
            ref: String,
            rangeHeader: String?
        ): Map<String, String> {
            val reqHeaders = LinkedHashMap<String, String>()
            reqHeaders["User-Agent"] = ua
            if (ref.startsWith("http")) reqHeaders["Referer"] = ref
            val urlHost = hostOf(url)
            val refHost = hostOf(ref)

            stored?.forEach { (k, v) ->
                if (v.isBlank() || isDisallowedBrowserHeader(k)) return@forEach
                if (k.equals("Cookie", ignoreCase = true) && urlHost.isNotBlank() && refHost.isNotBlank() && urlHost != refHost) {
                    return@forEach
                }
                reqHeaders[k] = v
            }

            if (reqHeaders.keys.none { it.equals("Accept", ignoreCase = true) }) {
                reqHeaders["Accept"] = "*/*"
            }

            val dynamicCookie = runCatching { CookieManager.getInstance().getCookie(url) ?: "" }.getOrDefault("")
            if (dynamicCookie.isNotEmpty()) {
                reqHeaders["Cookie"] = dynamicCookie
            }

            if (!rangeHeader.isNullOrBlank() && !rangeHeader.equals("bytes=0-", ignoreCase = true)) {
                reqHeaders["Range"] = rangeHeader
            }
            return reqHeaders
        }

        private fun executeUpstream(
            url: String,
            baseHeaders: Map<String, String>,
            method: String,
            rangeHeader: String?
        ): okhttp3.Response? {
            val activeClients = clients.ifEmpty { listOf(app.baseClient) }
            val urlHost = hostOf(url)
            val targetOrigin = Regex("""^(https?://[^/]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
            val effUa = baseHeaders["User-Agent"]?.takeIf { it.isNotBlank() } ?: ua
            val effRef = baseHeaders["Referer"]?.takeIf { it.startsWith("http") }
            val refOrigin = effRef?.let {
                Regex("""^(https?://[^/]+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)
            }
            val dynamicCookie = runCatching { CookieManager.getInstance().getCookie(url) ?: "" }.getOrDefault("")

            fun addRange(m: LinkedHashMap<String, String>): LinkedHashMap<String, String> {
                if (!rangeHeader.isNullOrBlank() && !rangeHeader.equals("bytes=0-", ignoreCase = true)) {
                    m["Range"] = rangeHeader
                }
                return m
            }

            val rawModes = ArrayList<Pair<Int, Map<String, String>>>(5)
            rawModes.add(0 to baseHeaders)
            if (refOrigin != null) {
                rawModes.add(1 to addRange(LinkedHashMap<String, String>().apply {
                    put("User-Agent", effUa)
                    put("Accept", "*/*")
                    put("Referer", "$refOrigin/")
                    put("Origin", refOrigin)
                    if (dynamicCookie.isNotEmpty()) put("Cookie", dynamicCookie)
                }))
            }
            if (effRef != null) {
                rawModes.add(2 to addRange(LinkedHashMap<String, String>().apply {
                    put("User-Agent", effUa)
                    put("Accept", "*/*")
                    put("Referer", effRef)
                    if (dynamicCookie.isNotEmpty()) put("Cookie", dynamicCookie)
                }))
            }
            if (targetOrigin != null) {
                rawModes.add(3 to addRange(LinkedHashMap<String, String>().apply {
                    put("User-Agent", effUa)
                    put("Accept", "*/*")
                    put("Referer", "$targetOrigin/")
                    if (dynamicCookie.isNotEmpty()) put("Cookie", dynamicCookie)
                }))
            }
            rawModes.add(4 to addRange(LinkedHashMap<String, String>().apply {
                put("User-Agent", effUa)
                put("Accept", "*/*")
            }))

            val preferredMode = if (urlHost.isNotBlank()) hostWinningMode[urlHost] else null
            val orderedModes = if (preferredMode != null) {
                rawModes.sortedBy { if (it.first == preferredMode) 0 else 1 }
            } else {
                rawModes
            }

            var lastResp: okhttp3.Response? = null
            var lastErr = ""
            val retryableCodes = setOf(400, 401, 403, 406, 412, 429)
            val seenHdrMaps = HashSet<Map<String, String>>()

            for ((modeId, hdrSet) in orderedModes) {
                if (!seenHdrMaps.add(hdrSet)) continue
                for (client in activeClients) {
                    lastResp?.close()
                    lastResp = null
                    val callResult = runCatching {
                        val rb = Request.Builder().url(url)
                        if (method == "HEAD") rb.head() else rb.get()
                        hdrSet.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                        client.newCall(rb.build()).execute()
                    }
                    val resp = callResult.getOrNull()
                    if (resp != null) {
                        if (resp.code in 200..399) {
                            if (urlHost.isNotBlank()) hostWinningMode[urlHost] = modeId
                            return resp
                        }
                        lastResp = resp
                        if (resp.code !in retryableCodes) break
                    } else {
                        lastErr = callResult.exceptionOrNull()?.let { "${it.javaClass.simpleName}:${it.message}" }.orEmpty()
                    }
                }
                if (lastResp != null && lastResp.code !in retryableCodes) break
            }
            if (lastResp == null && lastErr.isNotBlank()) {
                logProxyFail("NET", 0, url, lastErr.take(80))
            }
            return lastResp
        }

        private fun handle(c: Socket) {
            var upstream: okhttp3.Response? = null
            try {
                c.soTimeout = 30_000
                val inp = BufferedReader(InputStreamReader(c.getInputStream()))
                val first = inp.readLine() ?: return
                var reqRange: String? = null
                var hLines = 0
                while (hLines < 64) {
                    val l = inp.readLine() ?: break
                    if (l.isEmpty()) break
                    if (l.startsWith("Range:", ignoreCase = true)) {
                        reqRange = l.substringAfter(':').trim().takeIf { it.isNotBlank() }
                    }
                    hLines++
                }
                val reqParts = first.split(" ")
                val method = reqParts.getOrNull(0)?.uppercase() ?: "GET"
                val raw = reqParts.getOrNull(1) ?: return
                val out = c.getOutputStream()
                if (raw.startsWith("/ping")) {
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                val p = params(raw)
                val ref = p["r"]?.takeIf { it.startsWith("http") } ?: defaultReferer
                val hk = p["hk"].orEmpty()
                val isRawBin = p["raw"] == "1"
                val target = p["u"]?.takeIf { it.startsWith("http") } ?: run {
                    logProxyFail("BAD_URL", 400, raw)
                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                val isLikelyM3u8 = raw.startsWith("/p.m3u8")
                val isLikelyMpd = raw.startsWith("/p.mpd")
                val stored = if (hk.isNotBlank()) synchronized(headerStore) { headerStore[hk] } else null
                val isManifest = isLikelyM3u8 || isLikelyMpd

                if (isManifest) {
                    val cached = synchronized(playlistCache) { playlistCache[target] }
                    if (cached != null && System.currentTimeMillis() - cached.ts < cached.ttlMs) {
                        val txt = String(cached.bytes, Charsets.UTF_8)
                        val trim = stripBomAndLeading(txt)
                        val isMpdBody = isLikelyMpd || trim.contains("<MPD", true)
                        val body = if (isMpdBody) {
                            rewriteMpd(txt, cached.finalUrl).toByteArray(Charsets.UTF_8)
                        } else {
                            rewriteM3u8(txt, cached.finalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                        }
                        val ct = if (isMpdBody) "application/dash+xml" else "application/vnd.apple.mpegurl"
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: $ct\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        if (method != "HEAD") out.write(body)
                        out.flush()
                        return
                    }
                }

                val effMethod = if (method == "HEAD" && !isManifest) "HEAD" else "GET"
                val effRange = if (isManifest) null else reqRange
                val reqHeaders = buildSanitizedHeaders(target, stored, ref, effRange)
                upstream = executeUpstream(target, reqHeaders, effMethod, effRange)
                if (upstream == null) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                val rCode = upstream.code
                val rCt = upstream.header("Content-Type") ?: "application/octet-stream"
                val rFinalUrl = upstream.request.url.toString()
                val rContentLen = upstream.header("Content-Length")?.toLongOrNull() ?: -1L
                val rContentRange = upstream.header("Content-Range")
                val rAcceptRanges = upstream.header("Accept-Ranges")

                if (rCode >= 400) {
                    logProxyFail("UPSTREAM", rCode, rFinalUrl)
                    out.write("HTTP/1.1 $rCode Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                val isTextOrManifestCt = rCt.contains("mpegurl", true) || rCt.contains("dash+xml", true) || rCt.startsWith("text/", true)
                val shouldStreamDirect = !isManifest && !isTextOrManifestCt &&
                    (rCode == 206 || rContentLen > MAX_STREAM_IN_MEMORY || method == "HEAD" || isRawBin)
                if (shouldStreamDirect) {
                    val statusLine = if (rCode == 206) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                    val hdr = StringBuilder()
                    hdr.append(statusLine).append("\r\n")
                    hdr.append("Content-Type: ").append(rCt).append("\r\n")
                    hdr.append("Access-Control-Allow-Origin: *\r\n")
                    if (!rAcceptRanges.isNullOrBlank()) hdr.append("Accept-Ranges: ").append(rAcceptRanges).append("\r\n")
                    if (!rContentRange.isNullOrBlank()) hdr.append("Content-Range: ").append(rContentRange).append("\r\n")
                    if (rContentLen >= 0) hdr.append("Content-Length: ").append(rContentLen).append("\r\n")
                    hdr.append("Connection: close\r\n\r\n")
                    out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") {
                        upstream.body?.byteStream()?.use { bs ->
                            val buf = ByteArray(16_384)
                            while (true) {
                                val n = bs.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    out.flush()
                    return
                }

                val bytes = upstream.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) {
                    logProxyFail("EMPTY", 502, rFinalUrl)
                    out.write("HTTP/1.1 502 Empty Body\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                val textHead = stripBomAndLeading(String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8))
                val isM3u8Payload = !isRawBin && textHead.startsWith("#EXTM3U")
                if (isM3u8Payload) {
                    val txt = String(bytes, Charsets.UTF_8)
                    seedPlaylist(target, rFinalUrl, bytes)
                    val body = rewriteM3u8(txt, rFinalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(body)
                    out.flush()
                    return
                }

                val isMpdPayload = !isRawBin && (isLikelyMpd || textHead.contains("<MPD", ignoreCase = true))
                if (isMpdPayload) {
                    val txt = String(bytes, Charsets.UTF_8)
                    seedPlaylist(target, rFinalUrl, bytes)
                    val body = rewriteMpd(txt, rFinalUrl).toByteArray(Charsets.UTF_8)
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/dash+xml\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(body)
                    out.flush()
                    return
                }

                val off = if (isRawBin) -1 else tsOffset(bytes)
                val data = if (off > 0) bytes.copyOfRange(off, bytes.size) else bytes
                val type = if (off >= 0 && !isMp4Box(bytes)) "video/mp2t" else rCt
                out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(data)
                out.flush()
            } catch (_: Throwable) {
            } finally {
                try { upstream?.close() } catch (_: Throwable) {}
                try { c.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun extractOrigin(url: String): String =
        Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1) ?: ""

    private fun buildHeaderCandidates(
        capturedHeaders: Map<String, String>,
        targetOrigin: String,
        effectiveUa: String = UA
    ): List<Map<String, String>> {
        val cleaned = LinkedHashMap<String, String>()
        capturedHeaders.forEach { (k, v) ->
            val low = k.lowercase()
            if (low != "host" &&
                low != "content-length" &&
                low != "accept-encoding" &&
                low != "connection" &&
                !low.startsWith("sec-fetch-") &&
                !low.startsWith("sec-ch-ua") &&
                v.isNotBlank()
            ) {
                cleaned[k] = v
            }
        }
        cleaned["User-Agent"] = effectiveUa
        if (cleaned.keys.none { it.equals("Accept", ignoreCase = true) }) {
            cleaned["Accept"] = "*/*"
        }

        val list = ArrayList<Map<String, String>>(6)
        list.add(LinkedHashMap(cleaned))

        if (targetOrigin.startsWith("http")) {
            list.add(LinkedHashMap(cleaned).apply {
                put("Referer", "$targetOrigin/")
                put("Origin", targetOrigin)
            })
            list.add(LinkedHashMap(cleaned).apply {
                put("Referer", "$targetOrigin/")
                keys.removeAll { it.equals("Origin", ignoreCase = true) }
            })
        }

        list.add(LinkedHashMap(cleaned).apply {
            put("Referer", "$EMBED_BASE_URL/")
            put("Origin", EMBED_BASE_URL)
        })

        list.add(LinkedHashMap(cleaned).apply {
            put("Referer", "$MAIN_URL/")
            put("Origin", MAIN_URL)
        })

        list.add(LinkedHashMap(cleaned).apply {
            keys.removeAll { it.equals("Referer", ignoreCase = true) || it.equals("Origin", ignoreCase = true) }
        })

        return list.distinct()
    }

    private fun probeStreamBlocking(
        rawUrl: String,
        headerCandidates: List<Map<String, String>>
    ): ProbeOutcome {
        val isMp4 = Regex("""\.mp4(\?|$|#)""", RegexOption.IGNORE_CASE).containsMatchIn(rawUrl)
        var lastCode = 0

        for (baseHdrs in headerCandidates) {
            val reqB = Request.Builder().url(rawUrl)
            baseHdrs.forEach { (k, v) -> reqB.header(k, v) }
            if (isMp4) reqB.header("Range", "bytes=0-1023")

            val outcome = runCatching {
                httpClient.newCall(reqB.build()).execute().use { resp ->
                    lastCode = resp.code
                    if (!resp.isSuccessful) return@use null
                    val finalUrl = resp.request.url.toString()
                    val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                    val cl = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val peekBytes = runCatching { resp.peekBody(4096).bytes() }.getOrNull() ?: ByteArray(0)
                    val snippet = String(peekBytes, Charsets.UTF_8).removePrefix("\uFEFF").trimStart()

                    if (isMp4) {
                        if (snippet.startsWith("<!doctype", ignoreCase = true) ||
                            snippet.startsWith("<html", ignoreCase = true) ||
                            snippet.startsWith("{")
                        ) {
                            return@use null
                        }
                        ProbeOutcome(ExtractorLinkType.VIDEO, lastCode, baseHdrs, finalUrl)
                    } else {
                        val detected = when {
                            snippet.contains("#EXTM3U") || ct.contains("mpegurl") -> ExtractorLinkType.M3U8
                            snippet.contains("<MPD", ignoreCase = true) || ct.contains("dash+xml") -> ExtractorLinkType.DASH
                            snippet.startsWith("<!doctype", ignoreCase = true) ||
                                snippet.startsWith("<html", ignoreCase = true) ||
                                snippet.startsWith("{") -> null
                            ct.startsWith("video/") -> ExtractorLinkType.VIDEO
                            rawUrl.contains(".mpd", ignoreCase = true) || rawUrl.contains("dash-mpd", ignoreCase = true) ->
                                ExtractorLinkType.DASH
                            rawUrl.contains(".m3u8", ignoreCase = true) ->
                                ExtractorLinkType.M3U8
                            else -> null
                        }
                        if (detected != null) {
                            val manifestBytes = if ((detected == ExtractorLinkType.M3U8 || detected == ExtractorLinkType.DASH) && cl <= 2_097_152L) {
                                runCatching { resp.body?.bytes() ?: ByteArray(0) }.getOrDefault(ByteArray(0))
                            } else {
                                ByteArray(0)
                            }
                            ProbeOutcome(detected, lastCode, baseHdrs, finalUrl, manifestBytes)
                        } else {
                            null
                        }
                    }
                }
            }.getOrNull()

            if (outcome != null) return outcome
        }
        return ProbeOutcome(null, lastCode, headerCandidates.firstOrNull() ?: emptyMap())
    }

    private fun qualityFromHeight(height: Int?): Int = when {
        height == null -> Qualities.Unknown.value
        height >= 2100 -> Qualities.P2160.value
        height >= 1400 -> Qualities.P1440.value
        height >= 1000 -> Qualities.P1080.value
        height >= 700 -> Qualities.P720.value
        height >= 450 -> Qualities.P480.value
        height >= 340 -> Qualities.P360.value
        height >= 220 -> Qualities.P240.value
        else -> Qualities.P144.value
    }

    private fun absStreamUrl(base: String, rel: String): String {
        val cleanBase = base.substringBefore('#')
        val cleanRel = rel.trim().replace("\\/", "/")
        if (cleanRel.startsWith("http", ignoreCase = true)) return cleanRel
        if (cleanRel.startsWith("//")) return "https:$cleanRel"
        return runCatching { URI(cleanBase).resolve(cleanRel).toString() }.getOrElse {
            val origin = extractOrigin(cleanBase)
            if (cleanRel.startsWith("/")) origin + cleanRel else cleanBase.substringBeforeLast('/') + "/" + cleanRel
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffEmbedMasterStream(
        pageUrl: String,
        refererUrl: String?,
        seenRequests: MutableList<String>,
        probeFailures: MutableList<String>,
        timeoutMs: Long = 28_000L
    ): SniffAttempt {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val act = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
                val ctx = act ?: resolveAppContext()
                if (ctx == null) {
                    EmbedMasterLog.logAndCopy("Sniff", "Không có Context để tạo WebView")
                    cont.resume(SniffAttempt())
                    return@post
                }

                try {
                    val dm = ctx.resources.displayMetrics
                    val w = dm.widthPixels.coerceIn(720, 1440)
                    val h = dm.heightPixels.coerceIn(1280, 2560)
                    val wv = WebView(ctx)
                    val finished = AtomicBoolean(false)
                    val capturedSubs = Collections.synchronizedSet(LinkedHashSet<String>())
                    val probedUrls = Collections.synchronizedSet(HashSet<String>())
                    val targetOrigin = extractOrigin(pageUrl).ifBlank { EMBED_BASE_URL }
                    val targetHost = runCatching { URI(pageUrl).host.orEmpty() }.getOrDefault("")
                    val currentPageUrl = AtomicReference(pageUrl)
                    val currentOrigin = AtomicReference(targetOrigin)
                    val recentReqHeaders = ConcurrentHashMap<String, Map<String, String>>()
                    val capturedManifests = ConcurrentHashMap<String, String>()
                    // Giữ nguyên User-Agent gốc của Android WebView để Cloudflare Turnstile không phát hiện sai lệch fingerprint
                    val webViewUa = runCatching { wv.settings.userAgentString }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: UA

                    val bgHolder = FrameLayout(ctx).apply {
                        alpha = 0.01f
                        translationZ = -999f
                        isClickable = false
                        isFocusable = false
                    }
                    var bgAddedToDecor = false
                    var cfDialog: Dialog? = null
                    var cfDialogContainer: FrameLayout? = null
                    var cfShown = false
                    var cfPendingShowRunnable: Runnable? = null
                    var cfPollRunnable: Runnable? = null

                    fun dismissCfDialogAndRestoreBg() {
                        cfPendingShowRunnable?.let { handler.removeCallbacks(it) }
                        cfPendingShowRunnable = null
                        cfPollRunnable?.let { handler.removeCallbacks(it) }
                        cfPollRunnable = null
                        if (!cfShown) return
                        cfShown = false
                        runCatching { CookieManager.getInstance().flush() }
                        runCatching {
                            cfDialogContainer?.removeView(wv)
                            cfDialog?.dismiss()
                        }
                        cfDialog = null
                        cfDialogContainer = null
                        runCatching {
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            bgHolder.addView(
                                wv,
                                FrameLayout.LayoutParams(w, h)
                            )
                        }
                    }

                    fun finish(attempt: SniffAttempt) {
                        if (!finished.compareAndSet(false, true)) return
                        handler.removeCallbacksAndMessages(null)
                        runCatching { CookieManager.getInstance().flush() }
                        runCatching {
                            cfDialogContainer?.removeView(wv)
                            cfDialog?.dismiss()
                        }
                        cfDialog = null
                        cfDialogContainer = null
                        try {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            if (bgAddedToDecor) {
                                (bgHolder.parent as? ViewGroup)?.removeView(bgHolder)
                            }
                            wv.destroy()
                        } catch (_: Exception) { }
                        cont.resume(attempt)
                    }

                    var mainTimeoutRunnable = Runnable {
                        finish(SniffAttempt())
                    }

                    fun resetTimeout(delayMs: Long) {
                        handler.removeCallbacks(mainTimeoutRunnable)
                        mainTimeoutRunnable = Runnable { finish(SniffAttempt()) }
                        handler.postDelayed(mainTimeoutRunnable, delayMs)
                    }

                    val streamRegex = Regex(
                        """\.(m3u8|mpd|mp4)(\?|$|#)|master\.txt|playlist\.txt|/playlist(\?|$|/)|/manifest(\?|$|/)|/dash-mpd(\?|$)|/hls/|/m3u8|/proxy\?url=|mime=video|/api/stream/""",
                        RegexOption.IGNORE_CASE
                    )
                    val segmentOrAssetRegex = Regex(
                        """\.(ts|m4s|aac|mp3|css|png|jpe?g|webp|gif|svg|ico|woff2?|ttf)(\?|$)|/blank\.mp4""",
                        RegexOption.IGNORE_CASE
                    )
                    val jsAssetRegex = Regex("""\.js(\?|$)""", RegexOption.IGNORE_CASE)
                    val subRegex = Regex("""\.(vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)

                    fun verifyCapturedM3u8Text(
                        syntheticOrReqUrl: String,
                        baseOrigin: String,
                        m3u8Text: String
                    ): VerifiedSniffResult? {
                        val trim = m3u8Text.removePrefix("\uFEFF").trimStart()
                        if (!trim.startsWith("#EXTM3U")) return null
                        val lines = trim.replace("\r\n", "\n").lines()
                        val hasBlobChild = lines.any { line ->
                            val t = line.trim()
                            t.startsWith("blob:", ignoreCase = true) ||
                                t.contains("URI=\"blob:", ignoreCase = true) ||
                                t.contains("URI='blob:", ignoreCase = true)
                        }
                        if (hasBlobChild) return null

                        val firstHttpUrl = lines.firstOrNull { line ->
                            val t = line.trim()
                            t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)
                        }?.trim() ?: Regex("""URI=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
                            .find(trim)?.groupValues?.getOrNull(1) ?: return null

                        val origin = extractOrigin(firstHttpUrl).ifBlank { baseOrigin }
                        val baseHdrs = HashMap<String, String>()
                        recentReqHeaders[syntheticOrReqUrl]?.forEach { (k, v) -> baseHdrs[k] = v }
                        if (baseHdrs.keys.none { it.equals("Referer", ignoreCase = true) }) {
                            baseHdrs["Referer"] = "$baseOrigin/"
                        }
                        if (baseHdrs.keys.none { it.equals("Origin", ignoreCase = true) }) {
                            baseHdrs["Origin"] = baseOrigin
                        }
                        val candidates = buildHeaderCandidates(baseHdrs, origin, webViewUa)

                        for (hdrSet in candidates) {
                            val okHdrs = runCatching {
                                val rb = Request.Builder().url(firstHttpUrl)
                                hdrSet.forEach { (k, v) -> rb.header(k, v) }
                                httpClient.newCall(rb.build()).execute().use { resp ->
                                    if (!resp.isSuccessful) return@use null
                                    val peek = runCatching { resp.peekBody(512).string() }.getOrDefault("")
                                    val low = peek.trimStart().lowercase()
                                    if (low.startsWith("<!doctype") || low.startsWith("<html")) return@use null
                                    hdrSet
                                }
                            }.getOrNull()
                            if (okHdrs != null) {
                                val subsSnapshot = synchronized(capturedSubs) { capturedSubs.toList() }
                                return VerifiedSniffResult(
                                    url = syntheticOrReqUrl,
                                    finalUrl = "$baseOrigin/",
                                    linkType = ExtractorLinkType.M3U8,
                                    statusCode = 200,
                                    workingHeaders = okHdrs,
                                    effectiveUa = webViewUa,
                                    manifestBytes = trim.toByteArray(Charsets.UTF_8),
                                    subs = subsSnapshot
                                )
                            }
                        }
                        return null
                    }

                    fun triggerProbe(streamUrl: String, rawHeaders: Map<String, String>, force: Boolean = false) {
                        if (finished.get()) return
                        val cleanUrl = streamUrl.trim()
                        if (!cleanUrl.startsWith("http", ignoreCase = true)) return
                        if (blockedWebViewDomains.any { cleanUrl.contains(it, ignoreCase = true) }) return
                        if (cleanUrl.contains("challenges.cloudflare.com", ignoreCase = true)) return
                        if (!force && (segmentOrAssetRegex.containsMatchIn(cleanUrl) || jsAssetRegex.containsMatchIn(cleanUrl))) return
                        if (!probedUrls.add(cleanUrl)) return

                        val capturedHdrs = HashMap<String, String>()
                        recentReqHeaders[cleanUrl]?.forEach { (k, v) -> capturedHdrs[k] = v }
                        rawHeaders.forEach { (k, v) -> if (v.isNotBlank()) capturedHdrs[k] = v }
                        val effOrigin = currentOrigin.get().ifBlank { targetOrigin }
                        if (capturedHdrs.keys.none { it.equals("Referer", ignoreCase = true) }) {
                            capturedHdrs["Referer"] = "$effOrigin/"
                        }
                        if (capturedHdrs.keys.none { it.equals("Origin", ignoreCase = true) }) {
                            capturedHdrs["Origin"] = effOrigin
                        }
                        val cookie = runCatching { CookieManager.getInstance().getCookie(cleanUrl) ?: "" }.getOrDefault("")
                        if (cookie.isNotEmpty() && capturedHdrs.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                            capturedHdrs["Cookie"] = cookie
                        }

                        Thread {
                            if (finished.get()) return@Thread
                            val candidates = buildHeaderCandidates(capturedHdrs, effOrigin, webViewUa)
                            val outcome = probeStreamBlocking(cleanUrl, candidates)
                            if (finished.get()) return@Thread

                            val detectedType = outcome.linkType
                            if (detectedType != null) {
                                val subsSnapshot = synchronized(capturedSubs) { capturedSubs.toList() }
                                val verified = VerifiedSniffResult(
                                    url = cleanUrl,
                                    finalUrl = outcome.finalUrl.ifBlank { cleanUrl },
                                    linkType = detectedType,
                                    statusCode = outcome.statusCode,
                                    workingHeaders = outcome.workingHeaders,
                                    effectiveUa = webViewUa,
                                    manifestBytes = outcome.manifestBytes,
                                    subs = subsSnapshot
                                )
                                handler.post { finish(SniffAttempt(result = verified)) }
                            } else {
                                val capturedTxt = capturedManifests[cleanUrl]
                                if (!capturedTxt.isNullOrBlank()) {
                                    val synth = verifyCapturedM3u8Text(cleanUrl, effOrigin, capturedTxt)
                                    if (synth != null && !finished.get()) {
                                        handler.post { finish(SniffAttempt(result = synth)) }
                                        return@Thread
                                    }
                                }
                                synchronized(probeFailures) {
                                    if (probeFailures.size < 12) {
                                        probeFailures.add("HTTP ${outcome.statusCode} -> ${cleanUrl.take(120)}")
                                    }
                                }
                            }
                        }.apply { isDaemon = true }.start()
                    }

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        blockNetworkImage = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    val antiPopAndHookJs = """
                        (function(){
                            var _emBr = null;
                            try {
                                _emBr = window.__emBridge || window.__emBrRef || null;
                                if (_emBr) window.__emBrRef = _emBr;
                            } catch(e){}
                            var emEmit = function(kind, val) {
                                var s = String(val === undefined || val === null ? '' : val);
                                try {
                                    var br = _emBr || window.__emBridge || window.__emBrRef;
                                    if (br && typeof br.post === 'function') {
                                        br.post(String(kind), s);
                                        return;
                                    }
                                } catch(e){}
                                try { console.log('EM_' + kind + ':' + s); } catch(e){}
                            };
                            try {
                                localStorage.setItem('shown_at', String(Date.now()));
                                window.open = function(){ return {closed:false, focus:function(){}, close:function(){}, blur:function(){}}; };
                            } catch(e){}
                            try {
                                var anchors = document.querySelectorAll('a[target="_blank"]');
                                for (var ai = 0; ai < anchors.length; ai++) {
                                    anchors[ai].style.pointerEvents = 'none';
                                }
                            } catch(e){}
                            if (!window.__emHooked) {
                                window.__emHooked = true;
                                window.__emBlobs = window.__emBlobs || {};
                                var inspectText = function(txt, reqUrl, ct) {
                                    if (!txt || typeof txt !== 'string' || txt.length > 1500000) return;
                                    var trim = txt.replace(/^\uFEFF/, '').trim();
                                    if (trim.indexOf('#EXTM3U') === 0 || (trim.length < 250000 && trim.indexOf('<MPD') !== -1)) {
                                        if (reqUrl && /^https?:/i.test(reqUrl)) {
                                            emEmit('MANIFEST', reqUrl + '\n' + trim.slice(0, 260000));
                                            emEmit('STREAM', reqUrl);
                                        }
                                    }
                                    var m = txt.match(/https?:\/\/[^\s"'<>\\]+(?:\.m3u8|\.mpd|\.mp4|master\.txt|playlist\.txt)[^\s"'<>\\]*/gi);
                                    if (m) {
                                        for (var i = 0; i < m.length && i < 10; i++) {
                                            emEmit('STREAM', m[i].replace(/\\\//g, '/'));
                                        }
                                    }
                                    var sm = txt.match(/https?:\/\/[^\s"'<>\\]+\.(?:vtt|srt)[^\s"'<>\\]*/gi);
                                    if (sm) {
                                        for (var j = 0; j < sm.length && j < 10; j++) {
                                            emEmit('SUB', sm[j].replace(/\\\//g, '/'));
                                        }
                                    }
                                };

                                var patchHlsCtor = function(HlsCtor) {
                                    if (!HlsCtor || HlsCtor.__emPatched) return HlsCtor;
                                    try {
                                        HlsCtor.__emPatched = true;
                                        if (HlsCtor.prototype && typeof HlsCtor.prototype.loadSource === 'function' && !HlsCtor.prototype.loadSource.__emPatched) {
                                            var origLoadSource = HlsCtor.prototype.loadSource;
                                            HlsCtor.prototype.loadSource = function(src) {
                                                try {
                                                    var s = String(src || '');
                                                    emEmit('LOG', 'Hls.loadSource:' + s.slice(0, 220));
                                                    if (/^https?:/i.test(s)) {
                                                        emEmit('STREAM', s);
                                                    } else if (/^blob:/i.test(s) && window.__emBlobs && window.__emBlobs[s]) {
                                                        emEmit('BLOB_M3U8', s + '\n' + window.__emBlobs[s]);
                                                    }
                                                } catch(e){}
                                                return origLoadSource.apply(this, arguments);
                                            };
                                            HlsCtor.prototype.loadSource.__emPatched = true;
                                        }
                                        if (HlsCtor.prototype && typeof HlsCtor.prototype.attachMedia === 'function' && !HlsCtor.prototype.attachMedia.__emPatched) {
                                            var origAttach = HlsCtor.prototype.attachMedia;
                                            HlsCtor.prototype.attachMedia = function() {
                                                try {
                                                    if (this.url) emEmit('LOG', 'Hls.attach:' + String(this.url).slice(0, 200));
                                                } catch(e){}
                                                return origAttach.apply(this, arguments);
                                            };
                                            HlsCtor.prototype.attachMedia.__emPatched = true;
                                        }
                                    } catch(e){}
                                    return HlsCtor;
                                };

                                if (window.Hls) {
                                    patchHlsCtor(window.Hls);
                                } else {
                                    try {
                                        var _hlsVal = undefined;
                                        Object.defineProperty(window, 'Hls', {
                                            configurable: true,
                                            enumerable: true,
                                            get: function() { return _hlsVal; },
                                            set: function(v) { _hlsVal = patchHlsCtor(v); }
                                        });
                                    } catch(e){}
                                }

                                if (window.URL && typeof URL.createObjectURL === 'function' && !URL.createObjectURL.__emPatched) {
                                    var origCreateObj = URL.createObjectURL;
                                    var readBlobText = function(blob, cb) {
                                        if (typeof blob.text === 'function') {
                                            blob.text().then(cb).catch(function(){});
                                            return;
                                        }
                                        try {
                                            var fr = new FileReader();
                                            fr.onload = function() { cb(typeof fr.result === 'string' ? fr.result : ''); };
                                            fr.readAsText(blob);
                                        } catch(e){}
                                    };
                                    URL.createObjectURL = function(obj) {
                                        var resUrl = origCreateObj.apply(this, arguments);
                                        try {
                                            if (obj && typeof obj.size === 'number' && obj.size > 0 && obj.size < 1500000) {
                                                var bType = String(obj.type || '');
                                                if (!/^image\/|^font\/|^audio\//i.test(bType)) {
                                                    readBlobText(obj, function(txt) {
                                                        if (!txt) return;
                                                        var head = txt.replace(/^\uFEFF/, '').trimStart();
                                                        if (head.indexOf('#EXTM3U') === 0 || head.indexOf('<MPD') !== -1 || /mpegurl|dash/i.test(bType)) {
                                                            window.__emBlobs[resUrl] = head;
                                                            emEmit('LOG', 'BlobURL:' + resUrl + ' type=' + bType + ' len=' + head.length);
                                                            emEmit('BLOB_M3U8', resUrl + '\n' + head);
                                                        }
                                                    });
                                                }
                                            }
                                        } catch(e){}
                                        return resUrl;
                                    };
                                    URL.createObjectURL.__emPatched = true;
                                }

                                var origFetch = window.fetch;
                                if (origFetch && !origFetch.__emPatched) {
                                    var wrappedFetch = function(input) {
                                        var reqUrl = '';
                                        try {
                                            reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                                        } catch(e){}
                                        var p = origFetch.apply(this, arguments);
                                        try {
                                            if (p && typeof p.then === 'function') {
                                                p.then(function(r) {
                                                    try {
                                                        if (!r) return;
                                                        var finalU = r.url || reqUrl || '';
                                                        var ct = '';
                                                        try { ct = (r.headers && r.headers.get) ? (r.headers.get('content-type') || '') : ''; } catch(e){}
                                                        var isApi = /ndjson|scrapemaster|\/api\/sources|\/api\//i.test(finalU + ' ' + ct);
                                                        if (isApi && r.body && typeof r.body.getReader === 'function') {
                                                            try {
                                                                var cloneStream = r.clone();
                                                                var reader = cloneStream.body.getReader();
                                                                var dec = (typeof TextDecoder !== 'undefined') ? new TextDecoder('utf-8') : null;
                                                                var acc = '';
                                                                var lastEmittedLen = 0;
                                                                var pump = function() {
                                                                    reader.read().then(function(res) {
                                                                        if (res && res.value && dec && acc.length < 65536) {
                                                                            acc += dec.decode(res.value, {stream: !res.done});
                                                                            inspectText(acc, finalU, ct);
                                                                            if (acc.trim().length - lastEmittedLen >= 40) {
                                                                                lastEmittedLen = acc.trim().length;
                                                                                emEmit('API', finalU + '|' + acc.replace(/\s+/g, ' ').trim().slice(0, 320));
                                                                            }
                                                                        }
                                                                        if (res && !res.done && acc.length < 65536) {
                                                                            pump();
                                                                        } else if (acc.trim()) {
                                                                            emEmit('API', finalU + '|' + acc.replace(/\s+/g, ' ').trim().slice(0, 320));
                                                                        }
                                                                    }).catch(function(){});
                                                                };
                                                                pump();
                                                                return;
                                                            } catch(e){}
                                                        }
                                                        r.clone().text().then(function(txt) {
                                                            if (isApi && txt) {
                                                                emEmit('API', finalU + '|' + String(txt).replace(/\s+/g, ' ').trim().slice(0, 320));
                                                            }
                                                            inspectText(txt, finalU, ct);
                                                        }).catch(function(){});
                                                    } catch(e){}
                                                }).catch(function(){});
                                            }
                                        } catch(e){}
                                        return p;
                                    };
                                    wrappedFetch.__emPatched = true;
                                    window.fetch = wrappedFetch;
                                }

                                if (window.XMLHttpRequest && XMLHttpRequest.prototype) {
                                    var origOpen = XMLHttpRequest.prototype.open;
                                    if (origOpen && !origOpen.__emPatched) {
                                        XMLHttpRequest.prototype.open = function(method, url) {
                                            try { this.__emUrl = String(url || ''); } catch(e){}
                                            return origOpen.apply(this, arguments);
                                        };
                                        XMLHttpRequest.prototype.open.__emPatched = true;
                                    }
                                    var origSend = XMLHttpRequest.prototype.send;
                                    if (origSend && !origSend.__emPatched) {
                                        XMLHttpRequest.prototype.send = function() {
                                            var xhr = this;
                                            var apiSent = false;
                                            var checkXhr = function(isFinal) {
                                                try {
                                                    if (xhr.responseType && xhr.responseType !== '' && xhr.responseType !== 'text') return;
                                                    var txt = xhr.responseText || '';
                                                    var u = xhr.responseURL || xhr.__emUrl || '';
                                                    var ct = '';
                                                    try { ct = xhr.getResponseHeader('content-type') || ''; } catch(e){}
                                                    if ((isFinal || !apiSent) && txt.trim() && /ndjson|scrapemaster|\/api\/sources|\/api\//i.test(u + ' ' + ct)) {
                                                        if (isFinal) apiSent = true;
                                                        emEmit('API', u + '|' + txt.replace(/\s+/g, ' ').trim().slice(0, 320));
                                                    }
                                                    inspectText(txt, u, ct);
                                                } catch(e){}
                                            };
                                            xhr.addEventListener('progress', function(){ checkXhr(false); });
                                            xhr.addEventListener('load', function(){ checkXhr(true); });
                                            return origSend.apply(this, arguments);
                                        };
                                        XMLHttpRequest.prototype.send.__emPatched = true;
                                    }
                                }

                                window.addEventListener('message', function(ev) {
                                    try {
                                        if (ev && ev.data && typeof ev.data === 'object') {
                                            inspectText(JSON.stringify(ev.data), '', '');
                                        } else if (ev && typeof ev.data === 'string') {
                                            inspectText(ev.data, '', '');
                                        }
                                    } catch(e){}
                                });
                            }
                            try {
                                if (window.Hls && !window.Hls.__emPatched) {
                                    try {
                                        if (window.Hls.prototype && typeof window.Hls.prototype.loadSource === 'function') {
                                            var oLs = window.Hls.prototype.loadSource;
                                            window.Hls.prototype.loadSource = function(src) {
                                                try {
                                                    var s = String(src || '');
                                                    emEmit('LOG', 'Hls.loadSource:' + s.slice(0, 220));
                                                    if (/^https?:/i.test(s)) emEmit('STREAM', s);
                                                    else if (/^blob:/i.test(s) && window.__emBlobs && window.__emBlobs[s]) {
                                                        emEmit('BLOB_M3U8', s + '\n' + window.__emBlobs[s]);
                                                    }
                                                } catch(e){}
                                                return oLs.apply(this, arguments);
                                            };
                                            window.Hls.__emPatched = true;
                                        }
                                    } catch(e){}
                                }
                                var titleLow = (document.title || '').toLowerCase();
                                var bodyText = (document.body && document.body.innerText ? document.body.innerText : '').trim();
                                var bodyLow = bodyText.toLowerCase();
                                var hasCfFrame = !!document.querySelector('iframe[src*="challenges.cloudflare.com"]');
                                var hasCfEl = !!document.querySelector('#challenge-running, #challenge-stage, .cf-turnstile, [name="cf-turnstile-response"]');
                                var isCf = titleLow.indexOf('just a moment') !== -1 ||
                                    bodyLow.indexOf('performing security verification') !== -1 ||
                                    bodyLow.indexOf('verify you are human') !== -1 ||
                                    hasCfFrame || hasCfEl;

                                var curUrl = (location.href || '').slice(0, 80);
                                var t = (document.title || '').trim().slice(0, 40);
                                var htmlLen = (document.documentElement && document.documentElement.innerHTML) ? document.documentElement.innerHTML.length : 0;
                                var fCount = document.querySelectorAll('iframe').length;
                                var v = document.querySelector('video');
                                var vCount = document.querySelectorAll('video').length;
                                var vSrc = v ? (v.currentSrc || v.src || '') : '';
                                var vErr = (v && v.error) ? v.error.code : 0;
                                var hasHls = window.Hls ? 1 : 0;
                                var snippet = bodyText.replace(/\s+/g, ' ').slice(0, 75);
                                emEmit('STATE', (isCf ? '1' : '0') + '|' + t + '|u=' + curUrl + '|len=' + htmlLen + '|f=' + fCount + '|v=' + vCount + '|vs=' + (vSrc ? '1' : '0') + '|ve=' + vErr + '|hls=' + hasHls + '|txt=' + snippet);
                                if (isCf) {
                                    var cb = document.querySelector('input[type="checkbox"]');
                                    if (cb) { try { cb.click(); } catch(e){} }
                                    return;
                                }

                                try {
                                    if (performance && performance.getEntriesByType) {
                                        var entries = performance.getEntriesByType('resource') || [];
                                        for (var ri = 0; ri < entries.length; ri++) {
                                            var rn = entries[ri].name || '';
                                            if (/\.(m3u8|mpd|mp4|vtt|srt)(\?|$|#)|master\.txt|playlist\.txt/i.test(rn)) {
                                                inspectText(rn, '', '');
                                            }
                                        }
                                    }
                                } catch(e){}

                                var iframes = document.querySelectorAll('iframe');
                                for (var fi = 0; fi < iframes.length; fi++) {
                                    var fr = iframes[fi];
                                    try {
                                        if (fr.src && fr.src.indexOf('http') === 0) {
                                            emEmit('IFRAME', fr.src);
                                        }
                                        if (fr.contentWindow) {
                                            fr.contentWindow.postMessage({ source: 'embedmaster_player_command', command: 'play' }, '*');
                                        }
                                    } catch(e){}
                                }
                                try {
                                    window.postMessage({ source: 'embedmaster_player_command', command: 'play' }, '*');
                                } catch(e){}

                                ['player', 'pjs', 'playerjs'].forEach(function(k){
                                    try {
                                        var obj = window[k];
                                        if (obj && typeof obj.api === 'function') {
                                            var fileVal = obj.api('file');
                                            if (typeof fileVal === 'string' && fileVal.indexOf('http') !== -1) {
                                                inspectText(fileVal, '', '');
                                            }
                                            obj.api('play');
                                        }
                                    } catch(e){}
                                });

                                var sels = [
                                    '#oframeplayerjs', '[id^="pjs"] [id*="play" i]', '[class*="pjs" i] [class*="play" i]',
                                    '#bigPlay', '.jw-icon-display', '.jw-display-icon-container', '.jw-bigplay',
                                    '.plyr__control--overlaid', '[data-plyr="play"]', '.vjs-big-play-button',
                                    '.art-state', 'button[aria-label*="Play" i]', '[class*="play-btn" i]',
                                    '[class*="playButton" i]', '.play-button', '#play-button',
                                    '[data-action="play"]', '.em-play-btn', '#em-play'
                                ];
                                for (var k = 0; k < sels.length; k++) {
                                    var els = document.querySelectorAll(sels[k]);
                                    for (var j = 0; j < els.length; j++) { try { els[j].click(); } catch(e){} }
                                }

                                if (v) {
                                    if (v.currentSrc && v.currentSrc.indexOf('http') === 0) {
                                        emEmit('STREAM', v.currentSrc);
                                    } else if (v.currentSrc && v.currentSrc.indexOf('blob:') === 0) {
                                        emEmit('LOG', 'video.currentSrc=' + v.currentSrc);
                                    }
                                    if (v.src && v.src.indexOf('http') === 0) {
                                        emEmit('STREAM', v.src);
                                    }
                                    var vSources = document.querySelectorAll('video source');
                                    for (var vsi = 0; vsi < vSources.length; vsi++) {
                                        if (vSources[vsi].src && vSources[vsi].src.indexOf('http') === 0) {
                                            emEmit('STREAM', vSources[vsi].src);
                                        }
                                    }
                                    if (v.paused) {
                                        v.muted = true;
                                        var p = v.play();
                                        if (p && p.catch) p.catch(function(){});
                                    }
                                } else if (iframes.length === 0 && bodyLow.length > 0 && bodyLow.length < 400) {
                                    if (bodyLow.indexOf('not found') !== -1 || bodyLow.indexOf('no sources') !== -1 || bodyLow.indexOf('unavailable') !== -1) {
                                        emEmit('NOT_FOUND', bodyText.slice(0, 120));
                                    }
                                }
                            } catch(e){}
                        })();
                    """.trimIndent()

                    fun openCfDialogIfNeeded() {
                        if (finished.get() || cfShown || act == null || act.isFinishing || act.isDestroyed) return
                        cfShown = true
                        resetTimeout(75_000L)
                        EmbedMasterLog.logAndCopy("Cloudflare", "Hiện hộp thoại xác minh Turnstile cho người dùng")

                        runCatching {
                            val dlg = Dialog(act)
                            dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
                            dlg.setCancelable(true)
                            dlg.setCanceledOnTouchOutside(false)
                            dlg.setOnCancelListener {
                                EmbedMasterLog.logAndCopy("Cloudflare", "Người dùng hủy xác minh Cloudflare")
                                finish(SniffAttempt(result = null, cancelledByUser = true))
                            }

                            val pad = (12 * act.resources.displayMetrics.density).toInt()
                            val root = LinearLayout(act).apply {
                                orientation = LinearLayout.VERTICAL
                                setBackgroundColor(Color.parseColor("#181A20"))
                            }

                            val topBar = LinearLayout(act).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(pad, pad / 2, pad, pad / 2)
                                setBackgroundColor(Color.parseColor("#21242D"))
                            }

                            val titleBox = LinearLayout(act).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            }
                            val titleTv = TextView(act).apply {
                                text = "Xác minh bảo mật EmbedMaster"
                                setTextColor(Color.WHITE)
                                textSize = 15f
                            }
                            val subTv = TextView(act).apply {
                                text = "Chạm ô 'Verify you are human' bên dưới (tự đóng sau khi xong)"
                                setTextColor(Color.parseColor("#B0B7C3"))
                                textSize = 12f
                            }
                            titleBox.addView(titleTv)
                            titleBox.addView(subTv)

                            val closeBtn = Button(act).apply {
                                text = "Đóng"
                                setOnClickListener {
                                    dlg.cancel()
                                }
                            }
                            topBar.addView(titleBox)
                            topBar.addView(closeBtn)

                            val webHolder = FrameLayout(act).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    (dm.heightPixels * 0.68f).toInt().coerceAtLeast(600)
                                )
                            }

                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.alpha = 1f
                            wv.translationZ = 0f
                            wv.isFocusable = true
                            wv.isFocusableInTouchMode = true
                            webHolder.addView(
                                wv,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )

                            root.addView(topBar)
                            root.addView(webHolder)
                            dlg.setContentView(root)
                            dlg.window?.setLayout(
                                (dm.widthPixels * 0.94f).toInt(),
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                            cfDialog = dlg
                            cfDialogContainer = webHolder
                            dlg.show()

                            val poll = object : Runnable {
                                override fun run() {
                                    if (finished.get() || !cfShown) return
                                    runCatching { wv.evaluateJavascript(antiPopAndHookJs, null) }
                                    handler.postDelayed(this, 800)
                                }
                            }
                            cfPollRunnable = poll
                            handler.postDelayed(poll, 800)
                        }.onFailure {
                            cfShown = false
                            EmbedMasterLog.logAndCopy("Cloudflare Dialog Err", "${it.message}")
                        }
                    }

                    var lastStateLog = ""
                    val loggedIframes = Collections.synchronizedSet(HashSet<String>())
                    val loggedHooks = Collections.synchronizedSet(HashSet<String>())
                    val loggedApis = Collections.synchronizedSet(HashSet<String>())
                    var tapLoopStarted = false
                    var taps = 0
                    fun tap() {
                        if (finished.get()) return
                        if (!cfShown) {
                            taps++
                            try {
                                wv.evaluateJavascript(antiPopAndHookJs, null)
                                val t = SystemClock.uptimeMillis()
                                val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                                val u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                                wv.dispatchTouchEvent(d)
                                wv.dispatchTouchEvent(u)
                                d.recycle()
                                u.recycle()
                            } catch (_: Exception) { }
                        }
                        if (taps < 22) handler.postDelayed({ tap() }, 1_300)
                    }

                    val hookPollRunnable = object : Runnable {
                        override fun run() {
                            if (finished.get()) return
                            if (!cfShown) {
                                runCatching { wv.evaluateJavascript(antiPopAndHookJs, null) }
                            }
                            handler.postDelayed(this, 1_100)
                        }
                    }

                    fun handleBridgeMessage(kind: String, payload: String) {
                        if (finished.get()) return
                        when (kind) {
                            "STATE" -> {
                                val isCfNow = payload.startsWith("1|")
                                val stateLine = payload.take(210)
                                val coreState = payload.substringBefore("|txt=")
                                if (coreState != lastStateLog) {
                                    lastStateLog = coreState
                                    EmbedMasterLog.logAndCopy("WV State", stateLine)
                                }
                                val htmlLen = Regex("""\|len=(\d+)""").find(payload)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                                if (!isCfNow && htmlLen > 800 && !tapLoopStarted) {
                                    tapLoopStarted = true
                                    handler.postDelayed({ tap() }, 600)
                                }
                                if (payload.contains("u=chrome-error://", ignoreCase = true)) {
                                    handler.postDelayed({ finish(SniffAttempt()) }, 500L)
                                    return
                                }
                                if (isCfNow) {
                                    if (!cfShown && cfPendingShowRunnable == null && act != null) {
                                        val r = Runnable { openCfDialogIfNeeded() }
                                        cfPendingShowRunnable = r
                                        handler.postDelayed(r, 2_400L)
                                    }
                                } else {
                                    val wasCfShown = cfShown
                                    dismissCfDialogAndRestoreBg()
                                    if (wasCfShown) {
                                        resetTimeout(25_000L)
                                        handler.postDelayed({ tap() }, 700)
                                    }
                                }
                            }
                            "IFRAME" -> {
                                val iframeUrl = payload.trim()
                                if (loggedIframes.add(iframeUrl)) {
                                    EmbedMasterLog.logAndCopy("WV Iframe", iframeUrl.take(150))
                                }
                            }
                            "NOT_FOUND" -> {
                                EmbedMasterLog.logAndCopy("WV NotFound", payload)
                                finish(SniffAttempt())
                            }
                            "STREAM" -> {
                                val su = payload.trim()
                                if (su.startsWith("http") && !segmentOrAssetRegex.containsMatchIn(su)) {
                                    val effOrigin = currentOrigin.get().ifBlank { targetOrigin }
                                    triggerProbe(su, mapOf("Referer" to "$effOrigin/", "Origin" to effOrigin), force = true)
                                }
                            }
                            "SUB" -> {
                                val subUrl = payload.trim()
                                if (subUrl.startsWith("http") && !subUrl.contains("thumbnails.vtt", true)) {
                                    capturedSubs.add(subUrl)
                                }
                            }
                            "MANIFEST" -> {
                                val idx = payload.indexOf('\n')
                                if (idx > 0) {
                                    val mUrl = payload.substring(0, idx).trim()
                                    val mBody = payload.substring(idx + 1)
                                    if (mUrl.startsWith("http") && mBody.isNotBlank()) {
                                        capturedManifests[mUrl] = mBody
                                    }
                                }
                            }
                            "BLOB_M3U8" -> {
                                val idx = payload.indexOf('\n')
                                if (idx > 0) {
                                    val blobUrl = payload.substring(0, idx).trim()
                                    val mBody = payload.substring(idx + 1)
                                    val preview = mBody.lines().take(6).joinToString(" | ").take(200)
                                    if (loggedHooks.size < 25 && loggedHooks.add("BLOB:$blobUrl")) {
                                        EmbedMasterLog.logAndCopy("WV Blob", "$blobUrl -> $preview")
                                    }
                                    val effOrigin = currentOrigin.get().ifBlank { targetOrigin }
                                    val synthUrl = "$effOrigin/em-blob-${mBody.hashCode().toUInt()}.m3u8"
                                    handler.postDelayed({
                                        if (finished.get()) return@postDelayed
                                        Thread {
                                            if (finished.get()) return@Thread
                                            val verified = verifyCapturedM3u8Text(synthUrl, effOrigin, mBody)
                                            if (verified != null && !finished.get()) {
                                                handler.post { finish(SniffAttempt(result = verified)) }
                                            }
                                        }.apply { isDaemon = true }.start()
                                    }, 1_400L)
                                }
                            }
                            "API" -> {
                                val key = payload.take(180)
                                if (loggedApis.size < 12 && loggedApis.add(key)) {
                                    EmbedMasterLog.logAndCopy("WV API", payload.take(260))
                                }
                            }
                            "LOG" -> {
                                val key = payload.take(160)
                                if (loggedHooks.size < 25 && loggedHooks.add(key)) {
                                    EmbedMasterLog.logAndCopy("WV Hook", payload.take(220))
                                }
                            }
                        }
                    }

                    wv.addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun post(type: String?, payload: String?) {
                                val k = type ?: return
                                val v = payload ?: ""
                                handler.post { handleBridgeMessage(k, v) }
                            }
                        },
                        "__emBridge"
                    )

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false

                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            val msg = consoleMessage?.message() ?: return super.onConsoleMessage(consoleMessage)
                            when {
                                msg.startsWith("EM_STATE:") -> {
                                    handleBridgeMessage("STATE", msg.removePrefix("EM_STATE:"))
                                    return true
                                }
                                msg.startsWith("EM_IFRAME:") -> {
                                    handleBridgeMessage("IFRAME", msg.removePrefix("EM_IFRAME:"))
                                    return true
                                }
                                msg.startsWith("EM_NOT_FOUND:") -> {
                                    handleBridgeMessage("NOT_FOUND", msg.removePrefix("EM_NOT_FOUND:"))
                                    return true
                                }
                                msg.startsWith("EM_STREAM:") -> {
                                    handleBridgeMessage("STREAM", msg.removePrefix("EM_STREAM:"))
                                    return true
                                }
                                msg.startsWith("EM_SUB:") -> {
                                    handleBridgeMessage("SUB", msg.removePrefix("EM_SUB:"))
                                    return true
                                }
                                msg.startsWith("EM_API:") -> {
                                    handleBridgeMessage("API", msg.removePrefix("EM_API:"))
                                    return true
                                }
                                msg.startsWith("EM_LOG:") -> {
                                    handleBridgeMessage("LOG", msg.removePrefix("EM_LOG:"))
                                    return true
                                }
                            }
                            if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR &&
                                (msg.contains("embedmaster", true) || msg.contains("embdmstr", true) || msg.contains("scrapemaster", true))
                            ) {
                                EmbedMasterLog.logAndCopy("WV ConsoleErr", msg.take(180))
                            }
                            return super.onConsoleMessage(consoleMessage)
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            if (finished.get()) return null
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http", ignoreCase = true)) return null

                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }

                            val reqHdrs = request.requestHeaders
                            if (!reqHdrs.isNullOrEmpty() && !segmentOrAssetRegex.containsMatchIn(u) && !jsAssetRegex.containsMatchIn(u)) {
                                if (recentReqHeaders.size > 240) recentReqHeaders.clear()
                                recentReqHeaders[u] = reqHdrs
                            }

                            val isFontOrNoise = segmentOrAssetRegex.containsMatchIn(u) ||
                                u.contains("fonts.googleapis.com", ignoreCase = true) ||
                                u.contains("fonts.gstatic.com", ignoreCase = true)
                            if (!isFontOrNoise && seenRequests.size < 120) {
                                seenRequests.add(u.take(220))
                            }

                            if (subRegex.containsMatchIn(u) && !u.contains("thumbnails.vtt", true)) {
                                capturedSubs.add(u)
                            }

                            if (!u.contains("challenges.cloudflare.com", true) &&
                                streamRegex.containsMatchIn(u) &&
                                !segmentOrAssetRegex.containsMatchIn(u) &&
                                !jsAssetRegex.containsMatchIn(u)
                            ) {
                                triggerProbe(u, reqHdrs ?: emptyMap())
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val u = request?.url?.toString() ?: return false
                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) {
                                return true
                            }
                            if (request.isForMainFrame) {
                                val allowMain = u.contains("embedmaster.link", ignoreCase = true) ||
                                    u.contains("embedmaster.com", ignoreCase = true) ||
                                    u.contains("embdmstrplayer.com", ignoreCase = true) ||
                                    u.contains("embdmstr.", ignoreCase = true) ||
                                    u.contains("scrapemaster.net", ignoreCase = true) ||
                                    (targetHost.isNotBlank() && u.contains(targetHost, ignoreCase = true)) ||
                                    u.contains("challenges.cloudflare.com", ignoreCase = true)
                                if (allowMain) {
                                    currentPageUrl.set(u)
                                    extractOrigin(u).takeIf { it.startsWith("http") }?.let { currentOrigin.set(it) }
                                    return false
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && request.isRedirect) {
                                    EmbedMasterLog.logAndCopy("WV Redirect", u.take(150))
                                    currentPageUrl.set(u)
                                    extractOrigin(u).takeIf { it.startsWith("http") }?.let { currentOrigin.set(it) }
                                    return false
                                }
                                EmbedMasterLog.logAndCopy("WV BlockNav", u.take(150))
                                return true
                            }
                            return false
                        }

                        @SuppressLint("NewApi")
                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            val code = errorResponse?.statusCode ?: 0
                            val reqU = request?.url?.toString().orEmpty()
                            val isMain = request?.isForMainFrame == true
                            if (isMain || reqU.contains("embedmaster", true) || reqU.contains("embdmstr", true) || reqU.contains("scrapemaster", true) || reqU.contains("cloudflare", true)) {
                                EmbedMasterLog.logAndCopy("WV HTTP", "${if (isMain) "MAIN" else "SUB"} $code -> ${reqU.take(120)}")
                            }
                            if (isMain && code == 403 && (reqU.contains("embedmaster", true) || reqU.contains("embdmstr", true)) && !cfShown && cfPendingShowRunnable == null && act != null) {
                                val r = Runnable { openCfDialogIfNeeded() }
                                cfPendingShowRunnable = r
                                handler.postDelayed(r, 2_400L)
                            }
                        }

                        @SuppressLint("NewApi")
                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                EmbedMasterLog.logAndCopy(
                                    "WV Error",
                                    "${error?.errorCode} ${error?.description} -> ${request.url?.toString()?.take(120)}"
                                )
                                handler.postDelayed({ finish(SniffAttempt()) }, 500L)
                            }
                        }

                        @Suppress("DEPRECATION")
                        @Deprecated("Deprecated in Java")
                        override fun onReceivedError(
                            view: WebView?,
                            errorCode: Int,
                            description: String?,
                            failingUrl: String?
                        ) {
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                                EmbedMasterLog.logAndCopy("WV Error", "$errorCode $description -> ${failingUrl?.take(120)}")
                                handler.postDelayed({ finish(SniffAttempt()) }, 500L)
                            }
                        }

                        override fun onReceivedSslError(
                            view: WebView?,
                            sslHandler: SslErrorHandler?,
                            error: SslError?
                        ) {
                            EmbedMasterLog.logAndCopy(
                                "WV SSL",
                                "err=${error?.primaryError} url=${error?.url?.take(120)}"
                            )
                            sslHandler?.cancel()
                            val errU = error?.url.orEmpty()
                            if (errU.contains("embedmaster", true) || errU.contains("embdmstr", true)) {
                                handler.postDelayed({ finish(SniffAttempt()) }, 300L)
                            }
                        }

                        @SuppressLint("NewApi")
                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: RenderProcessGoneDetail?
                        ): Boolean {
                            EmbedMasterLog.logAndCopy("WV Crash", "RenderProcessGone")
                            handler.post { finish(SniffAttempt()) }
                            return true
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            if (!url.isNullOrBlank() && url.startsWith("http", ignoreCase = true)) {
                                currentPageUrl.set(url)
                                extractOrigin(url).takeIf { it.startsWith("http") }?.let { currentOrigin.set(it) }
                            }
                            try {
                                wv.evaluateJavascript(antiPopAndHookJs, null)
                            } catch (_: Exception) { }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            try {
                                wv.evaluateJavascript(antiPopAndHookJs, null)
                            } catch (_: Exception) { }
                            if (!tapLoopStarted) {
                                tapLoopStarted = true
                                handler.postDelayed({ tap() }, 900)
                            }
                        }
                    }

                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    wv.layout(0, 0, w, h)
                    bgHolder.addView(wv, FrameLayout.LayoutParams(w, h))
                    val decor = act?.window?.decorView as? ViewGroup
                    if (decor != null) {
                        decor.addView(bgHolder, ViewGroup.LayoutParams(w, h))
                        bgAddedToDecor = true
                    } else {
                        try {
                            act?.addContentView(bgHolder, ViewGroup.LayoutParams(w, h))
                        } catch (_: Exception) { }
                    }

                    resetTimeout(timeoutMs)
                    handler.postDelayed(hookPollRunnable, 1_200L)
                    if (!refererUrl.isNullOrBlank()) {
                        wv.loadUrl(pageUrl, mapOf("Referer" to refererUrl))
                    } else {
                        wv.loadUrl(pageUrl)
                    }
                } catch (e: Exception) {
                    EmbedMasterLog.logAndCopy("Sniff Exception", e.stackTraceToString().take(800))
                    cont.resume(SniffAttempt())
                }
            }
        }
    }

    private fun buildEmbedUrl(ref: MediaRef, idValue: String): String {
        val opts = "skin=onyx&welcome_page=off&autoplay=on"
        return if (ref.type == "tv") {
            val s = ref.season ?: 1
            val e = ref.episode ?: 1
            "$EMBED_BASE_URL/tv/$idValue/$s/$e?$opts"
        } else {
            "$EMBED_BASE_URL/movie/$idValue?$opts"
        }
    }

    private suspend fun <T> runIo(block: () -> T): T = suspendCoroutine { cont ->
        Thread {
            try {
                cont.resume(block())
            } catch (t: Throwable) {
                cont.resumeWithException(t)
            }
        }.apply {
            name = "EmbedMaster-IO"
            isDaemon = true
            start()
        }
    }

    private suspend fun probeDirectHttpFallback(
        embedUrl: String,
        seenRequests: MutableList<String>,
        probeFailures: MutableList<String>
    ): VerifiedSniffResult? {
        val rawInfo: List<String> = runIo {
            runCatching {
                val cookie = runCatching { CookieManager.getInstance().getCookie(embedUrl) ?: "" }.getOrDefault("")
                val reqB = Request.Builder()
                    .url(embedUrl)
                    .header("User-Agent", UA)
                    .header("Referer", "$MAIN_URL/")
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                if (cookie.isNotBlank()) reqB.header("Cookie", cookie)
                httpClient.newCall(reqB.build()).execute().use { resp ->
                    val fin = resp.request.url.toString()
                    val cf = resp.header("cf-mitigated").orEmpty()
                    val txt = runCatching { resp.peekBody(262_144).string() }.getOrDefault("")
                    listOf(resp.code.toString(), fin, cf, txt)
                }
            }.getOrElse { err ->
                listOf("0", embedUrl, "ERR:${err.javaClass.simpleName}:${err.message}", "")
            }
        }
        val statusCode = rawInfo[0].toIntOrNull() ?: 0
        val finalUrl = rawInfo[1]
        val cfHeader = rawInfo[2]
        val htmlBody = rawInfo[3]

        val title = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(htmlBody)?.groupValues?.getOrNull(1)?.trim()?.take(60).orEmpty()
        EmbedMasterLog.logAndCopy(
            "HTTP Check",
            "code=$statusCode cf=${cfHeader.ifBlank { "-" }} final=${finalUrl.take(90)} len=${htmlBody.length} title=$title"
        )

        if (statusCode !in 200..299 || htmlBody.isBlank()) return null
        if (htmlBody.contains("Just a moment", ignoreCase = true) ||
            htmlBody.contains("Performing security verification", ignoreCase = true)
        ) {
            return null
        }

        val origin = extractOrigin(finalUrl).ifBlank { EMBED_BASE_URL }
        val streamCandidates = Regex(
            """https?://[^\s"'<>\\]+(?:\.m3u8|\.mpd|\.mp4|master\.txt|playlist\.txt)[^\s"'<>\\]*""",
            RegexOption.IGNORE_CASE
        ).findAll(htmlBody.replace("\\/", "/")).map { it.value }.distinct().take(6).toList()

        for (su in streamCandidates) {
            val outcome: ProbeOutcome = runIo {
                val cands = buildHeaderCandidates(mapOf("Referer" to finalUrl, "Origin" to origin), origin, UA)
                probeStreamBlocking(su, cands)
            }
            if (outcome.linkType != null) {
                return VerifiedSniffResult(
                    url = su,
                    finalUrl = outcome.finalUrl.ifBlank { su },
                    linkType = outcome.linkType,
                    statusCode = outcome.statusCode,
                    workingHeaders = outcome.workingHeaders,
                    effectiveUa = UA,
                    manifestBytes = outcome.manifestBytes,
                    subs = emptyList()
                )
            }
        }

        val iframeCandidates = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(htmlBody)
            .map { absStreamUrl(finalUrl, it.groupValues[1]) }
            .filter {
                it.startsWith("http", ignoreCase = true) &&
                    !it.contains("challenges.cloudflare.com", ignoreCase = true) &&
                    blockedWebViewDomains.none { b -> it.contains(b, ignoreCase = true) }
            }
            .distinct()
            .take(2)
            .toList()

        for (ifr in iframeCandidates) {
            EmbedMasterLog.logAndCopy("HTTP Iframe", "Sniff: $ifr")
            val attempt = sniffEmbedMasterStream(ifr, finalUrl, seenRequests, probeFailures, timeoutMs = 20_000L)
            if (attempt.result != null) return attempt.result
        }
        return null
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        EmbedMasterLog.reset()
        EmbedMasterLocalProxy.clearRuntimeLogs()
        EmbedMasterLog.logAndCopy("Start", "EmbedMaster loadLinks: $data")

        val ref = parseRef(data) ?: run {
            EmbedMasterLog.logAndCopy("Error", "Dữ liệu không hợp lệ: $data")
            return false
        }

        var imdbId = ref.directImdbId?.takeIf { it.startsWith("tt", ignoreCase = true) }
            ?: imdbCache[ref.tmdbId]
            ?: ""
        if (imdbId.isBlank() && ref.tmdbId > 0) {
            imdbId = fetchImdbIdFromTmdb(ref.type, ref.tmdbId)
        }

        var subCount = EmbedMasterSubtitles.load(
            ctx = resolveAppContext(),
            isTv = ref.type == "tv",
            tmdbId = ref.tmdbId,
            season = ref.season,
            episode = ref.episode,
            imdbId = imdbId,
            ua = UA,
            subtitleCallback = subtitleCallback
        )
        val seenSubUrls = HashSet<String>()

        val embedTargets = LinkedHashSet<String>()
        if (ref.tmdbId > 0) {
            embedTargets.add(buildEmbedUrl(ref, ref.tmdbId.toString()))
        }
        if (imdbId.startsWith("tt", ignoreCase = true)) {
            embedTargets.add(buildEmbedUrl(ref, imdbId))
        }

        var emittedLinks = 0
        try {
            val seenReqs = mutableListOf<String>()
            val probeFailures = mutableListOf<String>()
            var sniffed: VerifiedSniffResult? = null
            var cancelledByUser = false

            for (embedUrl in embedTargets) {
                EmbedMasterLog.logAndCopy("EmbedMaster", "Sniff: $embedUrl")
                val attempt = sniffEmbedMasterStream(embedUrl, "$MAIN_URL/", seenReqs, probeFailures, timeoutMs = 28_000L)
                if (attempt.cancelledByUser) {
                    cancelledByUser = true
                    break
                }
                if (attempt.result != null) {
                    sniffed = attempt.result
                    break
                }
                val fallback = probeDirectHttpFallback(embedUrl, seenReqs, probeFailures)
                if (fallback != null) {
                    sniffed = fallback
                    break
                }
            }

            if (sniffed == null) {
                val distinctReqs = seenReqs.distinct()
                val nonJsReqs = distinctReqs.filterNot { it.contains(".js", ignoreCase = true) || it.contains(".css", ignoreCase = true) }
                val prioritized = (nonJsReqs + distinctReqs).distinct().take(30)
                val sampleReqs = prioritized.joinToString("\n")
                val failInfo = if (probeFailures.isNotEmpty()) "\nProbe dead:\n${probeFailures.joinToString("\n")}" else ""
                val msgPrefix = if (cancelledByUser) "Người dùng đã hủy xác minh Cloudflare" else "Không tìm thấy luồng sống từ embedmaster.link (${seenReqs.size} reqs)"
                EmbedMasterLog.logAndCopy(
                    "Miss",
                    "$msgPrefix$failInfo\nSample:\n$sampleReqs"
                )
            } else {
                for (subUrl in sniffed.subs) {
                    if (seenSubUrls.add(subUrl)) {
                        subtitleCallback.invoke(SubtitleFile("EmbedMaster • WebVTT", subUrl))
                        subCount++
                    }
                }

                val rawUrl = sniffed.url
                val resolvedBaseUrl = sniffed.finalUrl.ifBlank { rawUrl }
                val detectedType = sniffed.linkType
                val formatLabel = when (detectedType) {
                    ExtractorLinkType.DASH -> "DASH"
                    ExtractorLinkType.M3U8 -> "HLS"
                    else -> "MP4"
                }
                val usedReferer = sniffed.workingHeaders["Referer"]
                    ?: sniffed.workingHeaders["referer"]
                    ?: "$EMBED_BASE_URL/"

                EmbedMasterLocalProxy.ensureClients(httpClient)
                EmbedMasterLocalProxy.ua = sniffed.effectiveUa
                EmbedMasterLocalProxy.defaultReferer = usedReferer
                if (sniffed.manifestBytes.isNotEmpty()) {
                    EmbedMasterLocalProxy.seedPlaylist(rawUrl, resolvedBaseUrl, sniffed.manifestBytes)
                }
                val proxyPort = EmbedMasterLocalProxy.ensureStarted()
                val hk = EmbedMasterLocalProxy.registerHeaders(sniffed.workingHeaders)

                if (proxyPort > 0) {
                    when (detectedType) {
                        ExtractorLinkType.M3U8 -> {
                            val manifestText = if (sniffed.manifestBytes.isNotEmpty()) {
                                String(sniffed.manifestBytes, Charsets.UTF_8)
                            } else {
                                ""
                            }
                            val hasVariants = manifestText.contains("#EXT-X-STREAM-INF", ignoreCase = true)
                            val hasAudio = manifestText.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)

                            if (!hasAudio && hasVariants) {
                                val lines = manifestText.replace("\r\n", "\n").lines()
                                val variants = ArrayList<Pair<Int?, String>>(6)
                                val seenVarUrls = HashSet<String>()
                                for (i in lines.indices) {
                                    if (variants.size >= 6) break
                                    if (!lines[i].startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
                                    val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                                    val absVarUrl = absStreamUrl(resolvedBaseUrl, uri)
                                    if (!seenVarUrls.add(absVarUrl)) continue
                                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(lines[i])?.groupValues?.get(1)?.toIntOrNull()
                                    variants.add(height to absVarUrl)
                                }
                                for ((height, varUrl) in variants.sortedByDescending { it.first ?: 0 }) {
                                    val qLabel = height?.let { "${it}p" } ?: "HD"
                                    val proxiedVar = EmbedMasterLocalProxy.wrap(varUrl, playlist = true, ref = usedReferer, hk = hk)
                                    callback.invoke(
                                        newExtractorLink(
                                            source = "EmbedMaster",
                                            name = "EmbedMaster • $qLabel (Proxy)",
                                            url = proxiedVar,
                                            type = ExtractorLinkType.M3U8
                                        ) {
                                            this.referer = ""
                                            this.quality = qualityFromHeight(height)
                                            this.headers = emptyMap()
                                        }
                                    )
                                    emittedLinks++
                                }
                            }

                            val proxiedMaster = EmbedMasterLocalProxy.wrap(rawUrl, playlist = true, ref = usedReferer, hk = hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = "EmbedMaster",
                                    name = if (hasVariants) "EmbedMaster • Auto (Proxy)" else "EmbedMaster • HLS (Proxy)",
                                    url = proxiedMaster,
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = ""
                                    this.quality = Qualities.P1080.value
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++
                        }

                        ExtractorLinkType.DASH -> {
                            val proxiedDash = EmbedMasterLocalProxy.wrapDash(rawUrl, ref = usedReferer, hk = hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = "EmbedMaster",
                                    name = "EmbedMaster • DASH (Proxy)",
                                    url = proxiedDash,
                                    type = ExtractorLinkType.DASH
                                ) {
                                    this.referer = ""
                                    this.quality = Qualities.P1080.value
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++
                        }

                        else -> {
                            val proxiedVideo = EmbedMasterLocalProxy.wrap(rawUrl, playlist = false, ref = usedReferer, hk = hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = "EmbedMaster",
                                    name = "EmbedMaster • MP4 (Proxy)",
                                    url = proxiedVideo,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = ""
                                    this.quality = Qualities.P1080.value
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++
                        }
                    }
                } else {
                    val finalUrl = when (detectedType) {
                        ExtractorLinkType.M3U8 ->
                            if (rawUrl.contains(".m3u8", ignoreCase = true)) rawUrl else "$rawUrl#file.m3u8"
                        ExtractorLinkType.DASH ->
                            if (rawUrl.contains(".mpd", ignoreCase = true)) rawUrl else "$rawUrl#file.mpd"
                        else -> rawUrl
                    }

                    if (detectedType == ExtractorLinkType.M3U8) {
                        val m3u8Links = try {
                            M3u8Helper.generateM3u8(
                                source = "EmbedMaster",
                                streamUrl = finalUrl,
                                referer = usedReferer,
                                headers = sniffed.workingHeaders
                            )
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (m3u8Links.size > 1 || (m3u8Links.size == 1 && m3u8Links[0].quality != Qualities.Unknown.value)) {
                            m3u8Links.forEach { link ->
                                callback.invoke(link)
                                emittedLinks++
                            }
                        }
                    }

                    if (emittedLinks == 0) {
                        callback.invoke(
                            newExtractorLink(
                                source = "EmbedMaster",
                                name = "EmbedMaster • Auto ($formatLabel)",
                                url = finalUrl,
                                type = detectedType
                            ) {
                                this.referer = usedReferer
                                this.quality = Qualities.P1080.value
                                this.headers = sniffed.workingHeaders
                            }
                        )
                        emittedLinks++
                    }
                }

                EmbedMasterLog.logAndCopy(
                    "Live",
                    "HTTP ${sniffed.statusCode} ($formatLabel x$emittedLinks${if (proxyPort > 0) " Proxy" else ""}) -> ${rawUrl.take(120)}"
                )
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            EmbedMasterLog.logAndCopy("Err", "${e.message}")
        }

        EmbedMasterLog.logAndCopy(
            if (emittedLinks > 0) "Done" else "Failed",
            "Đã nạp $emittedLinks luồng phát & $subCount phụ đề."
        )
        return emittedLinks > 0
    }
}
