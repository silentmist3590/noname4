package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
            """(?:doubleclick|googlesyndication|adserver|analytics|pixel|trailer|preview|teaser|thumb|sprite|poster|storyboard|banner|promo|333xbet)""",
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

    private data class WebSub(val url: String, val label: String)
    private data class Sniffed(val media: Set<String>, val subs: List<WebSub>, val referer: String)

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
            println("Watcha: subtitle API mismatch ($label): ${e.message}")
        } catch (_: Throwable) {
        }
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val target = WatchaConfig.parseTarget(data) ?: run {
            println("Watcha: invalid data=$data")
            return@withContext false
        }

        // Tải phụ đề công khai song song (ưu tiên Tiếng Việt, dự phòng Tiếng Anh)
        val subsJob = async(Dispatchers.IO) {
            runCatching { fetchKeylessSubtitles(target) }.getOrDefault(emptyList())
        }

        val seenUrls = HashSet<String>()
        val emittedSubs = Collections.synchronizedSet(HashSet<String>())
        var emitted = 0

        for (pageUrl in WatchaConfig.candidatePages(target)) {
            if (emitted >= WatchaConfig.MAX_LINKS) break
            val sniffed = try {
                sniffPage(pageUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("Watcha: sniff($pageUrl) error: ${e.message}")
                continue
            }

            sniffed.subs
                .filter { emittedSubs.add(it.url) }
                .take(WatchaConfig.MAX_WEB_SUBS)
                .forEach { sub ->
                    safeEmitSub(subtitleCallback, normalizeSubLabel(sub.label, sub.url), sub.url)
                }

            for (mediaUrl in sniffed.media) {
                if (emitted >= WatchaConfig.MAX_LINKS) break
                if (!seenUrls.add(mediaUrl)) continue
                val ok = emitIfPlayable(mediaUrl, sniffed.referer, callback)
                if (ok) emitted++
            }
        }

        subsJob.await().forEach { (label, url) ->
            if (emittedSubs.add(url)) safeEmitSub(subtitleCallback, label, url)
        }

        println("Watcha: done -> $emitted links, ${emittedSubs.size} subs")
        emitted > 0
    }

    private suspend fun emitIfPlayable(
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pathNoQuery = url.substringBefore('#').substringBefore('?')
        val isHls = pathNoQuery.endsWith(".m3u8", ignoreCase = true) ||
            url.contains(".m3u8?", ignoreCase = true) ||
            pathNoQuery.endsWith("master.txt", ignoreCase = true)
        val isDash = pathNoQuery.endsWith(".mpd", ignoreCase = true) ||
            url.contains(".mpd?", ignoreCase = true)

        val origin = originOf(referer)
        val headers = mapOf(
            "User-Agent" to currentUa(),
            "Referer" to referer,
            "Origin" to origin
        )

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

        callback(
            newExtractorLink("Watcha", "Watcha · ${hostTag(url)} ($kindLabel)", url, type) {
                this.referer = referer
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
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Range", "bytes=0-4095")
                for ((k, v) in headers) {
                    if (k.isNotBlank() && v.isNotBlank()) setRequestProperty(k, v)
                }
            }
            if (conn.responseCode !in 200..299) return@withContext false
            val buf = ByteArray(2048)
            val n = conn.inputStream.use { it.read(buf) }
            if (n <= 0) return@withContext false
            val head = String(buf, 0, n, Charsets.UTF_8).trimStart('\uFEFF').trimStart()
            head.contains(expectedPrefix, ignoreCase = true)
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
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
        val media = Collections.synchronizedSet(LinkedHashSet<String>())
        val subsMap = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val firstHit = CompletableDeferred<Unit>()
        val holder = AtomicReference<WebView?>(null)
        val main = Handler(Looper.getMainLooper())

        fun recordMedia(rawUrl: String, forceMedia: Boolean = false) {
            val u = rawUrl.trim()
            if (!u.startsWith("http", ignoreCase = true)) return
            if ((!forceMedia && !MEDIA_EXT_RE.containsMatchIn(u)) || JUNK_MEDIA_RE.containsMatchIn(u)) return
            if (media.add(u)) firstHit.complete(Unit)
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
                s.mediaPlaybackRequiresUserGesture = false
                s.loadsImagesAutomatically = false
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
                        val accept = request.requestHeaders?.entries
                            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
                            ?.value?.lowercase().orEmpty()
                        when {
                            accept.contains("mpegurl") || accept.contains("dash+xml") ->
                                recordMedia(u, forceMedia = true)
                            MEDIA_EXT_RE.containsMatchIn(u) ->
                                recordMedia(u)
                            SUB_EXT_RE.containsMatchIn(u) ->
                                recordSub(u)
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        main.postDelayed({
                            holder.get()?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        }, 2_500L)
                    }
                }
                wv.loadUrl(pageUrl, mapOf("Referer" to "${WatchaConfig.SITE}/"))
            } catch (e: Exception) {
                println("Watcha: WebView init error: ${e.message}")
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

        val subsList = synchronized(subsMap) { subsMap.entries.map { WebSub(it.key, it.value) } }
        return Sniffed(media.toSet(), subsList, pageUrl)
    }
}
