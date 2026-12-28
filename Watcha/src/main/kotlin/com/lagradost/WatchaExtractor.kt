package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

class WatchaExtractor {

    companion object {
        private const val TAG = "Watcha"
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
        private const val REST_OS_UA = "trailers.to-UA"

        @Volatile
        var appContext: Context? = null

        @Volatile
        var userAgent: String = ""

        private val MEDIA_EXT_RE = Regex("""\.(?:m3u8|mpd|mp4|webm)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
        private val SUB_EXT_RE = Regex("""\.(?:vtt|srt|ass)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
        private val JUNK_MEDIA_RE = Regex(
            """(?:doubleclick|googlesyndication|adserver|analytics|pixel|trailer|preview|teaser|thumb|sprite|poster|storyboard|banner|promo|333xbet|favicon|\.js(?:[?#]|$)|\.css(?:[?#]|$)|\.png(?:[?#]|$)|\.jpg(?:[?#]|$)|\.webp(?:[?#]|$))""",
            RegexOption.IGNORE_CASE
        )

        private const val SNIFF_HELPER_JS = """
            (function() {
                try {
                    var bridge = window.WatchaBridge;
                    if (!bridge) return;
                    var tracks = document.querySelectorAll('track[src]');
                    for (var i = 0; i < tracks.length; i++) {
                        var t = tracks[i];
                        var src = t.src || t.getAttribute('src');
                        if (src) bridge.onSub(src, t.getAttribute('label') || t.getAttribute('srclang') || '');
                    }
                    var vids = document.querySelectorAll('video, source');
                    for (var j = 0; j < vids.length; j++) {
                        var v = vids[j];
                        var m = v.currentSrc || v.src || v.getAttribute('src');
                        if (m) bridge.onMedia(m);
                    }
                    var btns = document.querySelectorAll('button.vjs-big-play-button, .jw-icon-display, .play-btn, [aria-label*="play" i], .plyr__control--overlaid');
                    for (var k = 0; k < btns.length; k++) {
                        try { btns[k].click(); } catch (_e) {}
                    }
                } catch (_err) {}
            })();
        """
    }

    private data class CapturedMedia(
        val url: String,
        val referer: String,
        val origin: String,
        val acceptHint: String
    )

    private data class WebSub(val url: String, val label: String)
    private data class Sniffed(val media: List<CapturedMedia>, val subs: List<WebSub>)

    private fun currentUa(): String = userAgent.ifBlank { DEFAULT_UA }

    private fun originOf(url: String): String {
        return try {
            val u = URI(url)
            val scheme = u.scheme ?: "https"
            val host = u.host ?: return WatchaConfig.SITE
            "$scheme://$host"
        } catch (_: Exception) {
            WatchaConfig.SITE
        }
    }

    private fun hostTag(url: String): String {
        val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
            .lowercase()
            .removePrefix("www.")
        val parts = host.split('.').filter { it.isNotBlank() }
        return when {
            parts.size >= 3 && parts.takeLast(2).joinToString(".") in setOf("workers.dev", "pages.dev", "cloudfront.net") ->
                "${parts[0]}.${parts[parts.size - 2]}"
            parts.size >= 2 -> parts[parts.size - 2]
            else -> host.ifBlank { "Stream" }
        }.take(24)
    }

    private fun safeEmitSub(subtitleCallback: (SubtitleFile) -> Unit, label: String, url: String) {
        if (url.isBlank()) return
        try {
            subtitleCallback(SubtitleFile(label, url))
        } catch (e: LinkageError) {
            Log.w(TAG, "Subtitle API mismatch ($label): ${e.message}")
        } catch (_: Throwable) {
        }
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val target = WatchaConfig.parseTarget(data) ?: run {
            Log.w(TAG, "Invalid target data=$data")
            return@withContext false
        }

        val pageUrl = WatchaConfig.watchUrl(target)
        Log.i(TAG, "Opening watch page: $pageUrl")

        // Tải phụ đề công khai song song (ưu tiên Tiếng Việt, dự phòng Tiếng Anh)
        val subsJob = async(Dispatchers.IO) {
            runCatching { fetchKeylessSubtitles(target) }.getOrDefault(emptyList())
        }

        val emittedSubs = Collections.synchronizedSet(HashSet<String>())
        val sniffed = try {
            sniffPage(pageUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sniffPage($pageUrl) error: ${e.message}")
            Sniffed(emptyList(), emptyList())
        }

        sniffed.subs
            .filter { emittedSubs.add(it.url) }
            .take(WatchaConfig.MAX_WEB_SUBS)
            .forEach { sub ->
                safeEmitSub(subtitleCallback, normalizeSubLabel(sub.label, sub.url), sub.url)
            }

        // Ưu tiên HLS/DASH trước MP4
        val orderedMedia = sniffed.media.sortedBy { m ->
            val u = m.url.lowercase()
            when {
                u.contains(".m3u8") || u.contains("master.txt") || m.acceptHint.contains("mpegurl") -> 0
                u.contains(".mpd") || m.acceptHint.contains("dash+xml") -> 1
                else -> 2
            }
        }

        var emitted = 0
        for (item in orderedMedia) {
            if (emitted >= WatchaConfig.MAX_LINKS) break
            if (emitIfPlayable(item, callback)) emitted++
        }

        subsJob.await().forEach { (label, url) ->
            if (emittedSubs.add(url)) safeEmitSub(subtitleCallback, label, url)
        }

        Log.i(TAG, "Done -> $emitted/${orderedMedia.size} playable links, ${emittedSubs.size} subs")
        emitted > 0
    }

    private suspend fun emitIfPlayable(
        item: CapturedMedia,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val url = item.url
        val pathNoQuery = url.substringBefore('#').substringBefore('?')
        val isHls = pathNoQuery.endsWith(".m3u8", ignoreCase = true) ||
            url.contains(".m3u8?", ignoreCase = true) ||
            pathNoQuery.endsWith("master.txt", ignoreCase = true) ||
            item.acceptHint.contains("mpegurl")
        val isDash = pathNoQuery.endsWith(".mpd", ignoreCase = true) ||
            url.contains(".mpd?", ignoreCase = true) ||
            item.acceptHint.contains("dash+xml")

        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = currentUa()
        if (item.referer.isNotBlank()) headers["Referer"] = item.referer
        if (item.origin.isNotBlank()) headers["Origin"] = item.origin

        val type = when {
            isHls -> {
                if (!verifyStreamPrefix(url, headers, "#EXTM3U")) return false
                ExtractorLinkType.M3U8
            }
            isDash -> {
                if (!verifyStreamPrefix(url, headers, "<MPD")) return false
                ExtractorLinkType.DASH
            }
            else -> ExtractorLinkType.VIDEO
        }

        val kindLabel = when (type) {
            ExtractorLinkType.M3U8 -> "HLS"
            ExtractorLinkType.DASH -> "DASH"
            else -> "MP4"
        }

        Log.i(TAG, "Emitting $kindLabel: $url (ref=${item.referer})")
        callback(
            newExtractorLink("Watcha", "Watcha · ${hostTag(url)} ($kindLabel)", url, type) {
                this.referer = item.referer
                this.headers = headers
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    /** Kiểm tra HTTP 200..299 và chữ ký đầu manifest để tránh lỗi ExoPlayer 2004 / 3003 */
    private suspend fun verifyStreamPrefix(
        url: String,
        headers: Map<String, String>,
        expectedPrefix: String
    ): Boolean = withContext(Dispatchers.IO) {
        fun tryOnce(useRange: Boolean): Int {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    setRequestProperty("Accept", "*/*")
                    if (useRange) setRequestProperty("Range", "bytes=0-4095")
                    for ((k, v) in headers) {
                        if (k.isNotBlank() && v.isNotBlank()) setRequestProperty(k, v)
                    }
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "Stream check HTTP $code (range=$useRange): ${url.take(120)}")
                    return code
                }
                val buf = ByteArray(2048)
                val n = conn.inputStream.use { it.read(buf) }
                if (n <= 0) return -1
                val head = String(buf, 0, n, Charsets.UTF_8).trimStart('\uFEFF').trimStart()
                if (head.contains(expectedPrefix, ignoreCase = true)) {
                    200
                } else {
                    Log.w(TAG, "Stream check missing $expectedPrefix: ${head.take(80)}")
                    -2
                }
            } catch (e: Exception) {
                Log.w(TAG, "Stream check error: ${e.message}")
                -3
            } finally {
                conn?.disconnect()
            }
        }

        val first = tryOnce(useRange = true)
        if (first == 200) return@withContext true
        if (first == 400 || first == 403 || first == 416) {
            return@withContext tryOnce(useRange = false) == 200
        }
        false
    }

    private fun normalizeSubLabel(hint: String, url: String): String {
        val combined = "$hint $url".lowercase()
        return when {
            Regex("""(?:^|[/_\-.\s])(vi|vie|vietnamese)(?:$|[/_\-.\s])""").containsMatchIn(combined) -> "Vietnamese"
            Regex("""(?:^|[/_\-.\s])(en|eng|english)(?:$|[/_\-.\s])""").containsMatchIn(combined) -> "English"
            hint.isNotBlank() -> hint.trim().take(24)
            else -> "Web"
        }
    }

    // ===== Phụ đề công khai không cần API key (opensubtitles-v3.strem.io + rest.opensubtitles.org) =====
    private suspend fun fetchKeylessSubtitles(target: WatchaConfig.Target): List<Pair<String, String>> {
        val kind = if (target.isTv) "tv" else "movie"
        val extUrl = "${WatchaConfig.TMDB_API}/$kind/${target.id}/external_ids?api_key=${WatchaConfig.TMDB_KEY}"
        val imdbId = runCatching {
            val txt = app.get(extUrl, timeout = 8L).text.trim()
            if (txt.startsWith("{")) JSONObject(txt).optString("imdb_id").takeIf { it.startsWith("tt") } else null
        }.getOrNull() ?: return emptyList()

        val s = target.season ?: 1
        val e = target.episode ?: 1
        val stremioPath = if (target.isTv) "series/$imdbId:$s:$e" else "movie/$imdbId"
        val vi = mutableListOf<Pair<String, String>>()
        val en = mutableListOf<Pair<String, String>>()

        runCatching {
            val txt = app.get("https://opensubtitles-v3.strem.io/subtitles/$stremioPath.json", timeout = 8L).text.trim()
            if (txt.startsWith("{")) {
                val arr = JSONObject(txt).optJSONArray("subtitles") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("url").trim()
                    if (!u.startsWith("http", ignoreCase = true)) continue
                    val l = o.optString("lang").trim().lowercase()
                    when {
                        (l == "vie" || l == "vi") && vi.size < WatchaConfig.MAX_SUBS_PER_LANG ->
                            vi.add("Vietnamese" to u)
                        (l == "eng" || l == "en") && en.size < WatchaConfig.MAX_SUBS_PER_LANG ->
                            en.add("English" to u)
                    }
                    if (vi.size >= WatchaConfig.MAX_SUBS_PER_LANG && en.size >= WatchaConfig.MAX_SUBS_PER_LANG) break
                }
            }
        }
        if (vi.isNotEmpty()) return vi
        if (en.isNotEmpty()) return en

        val imdbDigits = imdbId.removePrefix("tt").trimStart('0').ifEmpty { imdbId.removePrefix("tt") }
        val restHeaders = mapOf("User-Agent" to REST_OS_UA, "X-User-Agent" to REST_OS_UA)
        for ((osLang, label, bucket) in listOf(Triple("vie", "Vietnamese", vi), Triple("eng", "English", en))) {
            val restUrl = if (target.isTv) {
                "https://rest.opensubtitles.org/search/episode-$e/imdbid-$imdbDigits/season-$s/sublanguageid-$osLang"
            } else {
                "https://rest.opensubtitles.org/search/imdbid-$imdbDigits/sublanguageid-$osLang"
            }
            runCatching {
                val txt = app.get(restUrl, headers = restHeaders, timeout = 8L).text.trim()
                if (txt.startsWith("[")) {
                    val arr = JSONArray(txt)
                    for (i in 0 until arr.length()) {
                        if (bucket.size >= WatchaConfig.MAX_SUBS_PER_LANG) break
                        val o = arr.optJSONObject(i) ?: continue
                        val idFile = o.optString("IDSubtitleFile").trim()
                        if (idFile.isBlank()) continue
                        val subUrl = "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$idFile"
                        bucket.add(label to subUrl)
                    }
                }
            }
            if (vi.isNotEmpty()) return vi
        }
        return en
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun sniffPage(pageUrl: String): Sniffed {
        val ctx = appContext ?: throw IllegalStateException("Context not initialized")
        val mediaMap = Collections.synchronizedMap(LinkedHashMap<String, CapturedMedia>())
        val subsMap = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val firstHit = CompletableDeferred<Unit>()
        val holder = AtomicReference<WebView?>(null)
        val main = Handler(Looper.getMainLooper())
        val defaultOrigin = originOf(pageUrl)

        fun recordMedia(
            rawUrl: String,
            referer: String = pageUrl,
            origin: String = defaultOrigin,
            acceptHint: String = "",
            forceMedia: Boolean = false
        ) {
            val u = rawUrl.trim()
            if (!u.startsWith("http", ignoreCase = true)) return
            if ((!forceMedia && !MEDIA_EXT_RE.containsMatchIn(u)) || JUNK_MEDIA_RE.containsMatchIn(u)) return
            val ref = referer.ifBlank { pageUrl }
            val orig = origin.ifBlank { originOf(ref) }
            val isNew = synchronized(mediaMap) {
                if (!mediaMap.containsKey(u)) {
                    mediaMap[u] = CapturedMedia(u, ref, orig, acceptHint)
                    true
                } else {
                    false
                }
            }
            if (isNew) {
                Log.i(TAG, "Captured media: $u (ref=$ref)")
                firstHit.complete(Unit)
            }
        }

        fun recordSub(rawUrl: String, label: String = "") {
            val u = rawUrl.trim()
            if (!u.startsWith("http", ignoreCase = true) || JUNK_MEDIA_RE.containsMatchIn(u)) return
            synchronized(subsMap) {
                if (!subsMap.containsKey(u)) subsMap[u] = label.trim()
            }
        }

        val bridge = object {
            @JavascriptInterface
            fun onMedia(url: String?) {
                if (!url.isNullOrBlank()) recordMedia(url)
            }

            @JavascriptInterface
            fun onSub(url: String?, label: String?) {
                if (!url.isNullOrBlank()) recordSub(url, label.orEmpty())
            }
        }

        main.post {
            try {
                val wv = WebView(ctx)
                holder.set(wv)
                val s = wv.settings
                s.javaScriptEnabled = true
                s.domStorageEnabled = true
                s.databaseEnabled = true
                s.mediaPlaybackRequiresUserGesture = false
                s.loadsImagesAutomatically = false
                s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                userAgent = s.userAgentString ?: userAgent

                val cookies = CookieManager.getInstance()
                cookies.setAcceptCookie(true)
                cookies.setAcceptThirdPartyCookies(wv, true)
                wv.addJavascriptInterface(bridge, "WatchaBridge")

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        val hdrs = request.requestHeaders.orEmpty()
                        val accept = hdrs.entries
                            .firstOrNull { it.key.equals("Accept", ignoreCase = true) }
                            ?.value?.lowercase().orEmpty()
                        val reqRef = hdrs.entries
                            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                            ?.value.orEmpty()
                        val reqOrigin = hdrs.entries
                            .firstOrNull { it.key.equals("Origin", ignoreCase = true) }
                            ?.value.orEmpty()
                        when {
                            accept.contains("mpegurl") || accept.contains("dash+xml") || accept.contains("video/") ->
                                recordMedia(u, reqRef, reqOrigin, accept, forceMedia = true)
                            MEDIA_EXT_RE.containsMatchIn(u) ->
                                recordMedia(u, reqRef, reqOrigin, accept)
                            SUB_EXT_RE.containsMatchIn(u) ->
                                recordSub(u)
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        Log.i(TAG, "onPageFinished: $url")
                        view?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        main.postDelayed({
                            holder.get()?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        }, 2_500L)
                        main.postDelayed({
                            holder.get()?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        }, 6_000L)
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        if (request?.isForMainFrame == true) {
                            Log.w(TAG, "MainFrame HTTP ${errorResponse?.statusCode}: ${request.url}")
                        }
                    }
                }
                wv.loadUrl(pageUrl, mapOf("Referer" to "${WatchaConfig.SITE}/"))
            } catch (e: Exception) {
                Log.w(TAG, "WebView init error: ${e.message}")
                firstHit.complete(Unit)
            }
        }

        withTimeoutOrNull(WatchaConfig.SNIFF_TIMEOUT_MS) {
            firstHit.await()
            delay(WatchaConfig.SNIFF_GRACE_MS)
        }

        val domFlush = CompletableDeferred<Unit>()
        main.post {
            try {
                holder.get()?.evaluateJavascript(SNIFF_HELPER_JS) { domFlush.complete(Unit) }
                    ?: domFlush.complete(Unit)
            } catch (_: Exception) {
                domFlush.complete(Unit)
            }
        }
        withTimeoutOrNull(800L) { domFlush.await() }

        main.post {
            try {
                holder.get()?.apply {
                    stopLoading()
                    removeJavascriptInterface("WatchaBridge")
                    loadUrl("about:blank")
                    removeAllViews()
                    destroy()
                }
            } catch (_: Exception) {
            }
        }

        val mediaList = synchronized(mediaMap) { mediaMap.values.toList() }
        val subsList = synchronized(subsMap) { subsMap.entries.map { WebSub(it.key, it.value) } }
        return Sniffed(mediaList, subsList)
    }
}
