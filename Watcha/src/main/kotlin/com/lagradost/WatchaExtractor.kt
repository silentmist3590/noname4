package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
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
import com.lagradost.cloudstream3.CommonActivity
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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class WatchaExtractor {

    companion object {
        private const val TAG = "Watcha"
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
        private const val REST_OS_UA = "trailers.to-UA"
        private const val SUBCAT_BASE = "https://www.subtitlecat.com"

        @Volatile
        var appContext: Context? = null

        @Volatile
        var userAgent: String = ""

        @Volatile
        private var cachedHttp: OkHttpClient? = null

        private fun httpClient(): OkHttpClient {
            return cachedHttp ?: app.baseClient.newBuilder()
                .connectTimeout(7, TimeUnit.SECONDS)
                .readTimeout(9, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
                .also { cachedHttp = it }
        }

        private val MEDIA_EXT_RE = Regex(
            """\.(?:m3u8|mpd|mp4|webm)(?:[?#]|$)|master\.txt|playlist\.txt|/playlist(?:[/?#]|$)|/manifest(?:[/?#]|$)|/hls/|/m3u8|/proxy\?url=|mime=video|/api/stream/|/dash-mpd""",
            RegexOption.IGNORE_CASE
        )
        private val SUB_EXT_RE = Regex(
            """\.(?:vtt|srt|ass)(?:[?#]|$)|(?:format|ext|type)=(?:vtt|srt|ass)""",
            RegexOption.IGNORE_CASE
        )
        private val JUNK_MEDIA_RE = Regex(
            """(?:doubleclick|googlesyndication|adserver|analytics|pixel|trailer|preview|teaser|thumb|sprite|poster|storyboard|banner|promo|333xbet|favicon|preroll|pre-roll|bumper|blank\.mp4|init\.mp4|\.m4s(?:[?#]|$)|\.ts(?:[?#]|$)|\.js(?:[?#]|$)|\.css(?:[?#]|$)|\.png(?:[?#]|$)|\.jpg(?:[?#]|$)|\.jpeg(?:[?#]|$)|\.webp(?:[?#]|$)|\.svg(?:[?#]|$)|\.woff2?(?:[?#]|$)|\.ttf(?:[?#]|$))""",
            RegexOption.IGNORE_CASE
        )
        private val BLOCKED_NAV_RE = Regex(
            """(?:doubleclick|googlesyndication|adserver|popads|exoclick|tsyndicate|juicyads|magsrv|realsrv|333xbet)""",
            RegexOption.IGNORE_CASE
        )

        private const val SNIFF_HELPER_JS = """
            (function() {
                try {
                    var bridge = window.WatchaBridge;
                    if (!bridge) return;
                    if (!window.__watchaHooked) {
                        window.__watchaHooked = true;
                        var scanText = function(txt, reqUrl) {
                            if (!txt || typeof txt !== 'string' || txt.length > 1500000) return;
                            var trim = txt.replace(/^\uFEFF/, '').trim();
                            if (trim.indexOf('#EXTM3U') === 0 || (trim.length < 250000 && trim.indexOf('<MPD') !== -1)) {
                                if (reqUrl && /^https?:/i.test(reqUrl)) bridge.onMediaForce(reqUrl);
                            }
                            var ms = txt.match(/https?:\/\/[^\s"'<>\\]+(?:\.m3u8|\.mpd|\.mp4|master\.txt|playlist\.txt)[^\s"'<>\\]*/gi);
                            if (ms) {
                                for (var i = 0; i < ms.length && i < 8; i++) {
                                    bridge.onMediaForce(ms[i].replace(/\\\//g, '/'));
                                }
                            }
                            var ss = txt.match(/https?:\/\/[^\s"'<>\\]+\.(?:vtt|srt)[^\s"'<>\\]*/gi);
                            if (ss) {
                                for (var j = 0; j < ss.length && j < 6; j++) {
                                    bridge.onSub(ss[j].replace(/\\\//g, '/'), '');
                                }
                            }
                        };
                        if (window.fetch) {
                            var origFetch = window.fetch;
                            window.fetch = function(input, init) {
                                var reqUrl = '';
                                try { reqUrl = (typeof input === 'string') ? input : (input && input.url) || ''; } catch (_e) {}
                                if (reqUrl && /\.(m3u8|mpd|mp4)|master\.txt|playlist|manifest|\/hls\/|\/proxy\?/i.test(reqUrl)) {
                                    bridge.onMediaForce(reqUrl);
                                }
                                return origFetch.apply(this, arguments).then(function(resp) {
                                    try {
                                        var ct = (resp.headers && resp.headers.get('content-type') || '').toLowerCase();
                                        if (ct.indexOf('mpegurl') !== -1 || ct.indexOf('dash+xml') !== -1) {
                                            if (reqUrl) bridge.onMediaForce(reqUrl);
                                        }
                                        if (ct.indexOf('text') !== -1 || ct.indexOf('json') !== -1 || ct.indexOf('mpegurl') !== -1 || ct.indexOf('xml') !== -1) {
                                            resp.clone().text().then(function(t) { scanText(t, resp.url || reqUrl); }).catch(function(){});
                                        }
                                    } catch (_e2) {}
                                    return resp;
                                });
                            };
                        }
                        if (window.XMLHttpRequest) {
                            var origOpen = XMLHttpRequest.prototype.open;
                            var origSend = XMLHttpRequest.prototype.send;
                            XMLHttpRequest.prototype.open = function(m, u) {
                                try { this.__watchaUrl = String(u || ''); } catch (_e) {}
                                return origOpen.apply(this, arguments);
                            };
                            XMLHttpRequest.prototype.send = function() {
                                var self = this;
                                self.addEventListener('load', function() {
                                    try {
                                        var u = self.responseURL || self.__watchaUrl || '';
                                        var ct = (self.getResponseHeader('content-type') || '').toLowerCase();
                                        if (ct.indexOf('mpegurl') !== -1 || ct.indexOf('dash+xml') !== -1) {
                                            if (u) bridge.onMediaForce(u);
                                        }
                                        if ((!self.responseType || self.responseType === 'text') && self.responseText) {
                                            scanText(self.responseText, u);
                                        }
                                    } catch (_e) {}
                                });
                                return origSend.apply(this, arguments);
                            };
                        }
                    }
                    if (window.Hls && window.Hls.prototype && !window.Hls.prototype.__watchaPatched) {
                        window.Hls.prototype.__watchaPatched = true;
                        var origLoad = window.Hls.prototype.loadSource;
                        if (typeof origLoad === 'function') {
                            window.Hls.prototype.loadSource = function(src) {
                                try {
                                    var s = String(src || '');
                                    bridge.onLog('Hls.loadSource: ' + s.slice(0, 180));
                                    if (/^https?:/i.test(s)) bridge.onMediaForce(s);
                                } catch (_e) {}
                                return origLoad.apply(this, arguments);
                            };
                        }
                    }
                    var ifrs = document.querySelectorAll('iframe[src]');
                    for (var fi = 0; fi < ifrs.length && fi < 6; fi++) {
                        var isrc = ifrs[fi].src || ifrs[fi].getAttribute('src');
                        if (isrc) bridge.onLog('IFRAME: ' + String(isrc).slice(0, 200));
                    }
                    var tracks = document.querySelectorAll('track[src]');
                    for (var i = 0; i < tracks.length; i++) {
                        var t = tracks[i];
                        var src = t.src || t.getAttribute('src');
                        if (src) bridge.onSub(src, t.getAttribute('label') || t.getAttribute('srclang') || '');
                    }
                    var vids = document.querySelectorAll('video, source');
                    for (var j = 0; j < vids.length; j++) {
                        var v = vids[j];
                        try { if (v.tagName === 'VIDEO') { v.muted = true; v.play(); } } catch (_p) {}
                        var m = v.currentSrc || v.src || v.getAttribute('src');
                        if (m) {
                            bridge.onLog('VIDEO: ' + String(m).slice(0, 200));
                            if (/^https?:/i.test(m)) bridge.onMediaForce(m);
                        }
                    }
                    var btns = document.querySelectorAll('button.vjs-big-play-button, .jw-icon-display, .play-btn, .play, [aria-label*="play" i], .plyr__control--overlaid');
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
    private data class TmdbMeta(val imdbId: String?, val title: String?, val year: Int?)
    private data class SubItem(val isVi: Boolean, val label: String, val url: String)

    private sealed class VerifyResult {
        data class Ok(val headers: LinkedHashMap<String, String>) : VerifyResult()
        data class Uncertain(val headers: LinkedHashMap<String, String>) : VerifyResult()
        object Rejected : VerifyResult()
    }

    private fun currentUa(): String = userAgent.ifBlank { DEFAULT_UA }

    private fun originOf(url: String): String {
        return try {
            val u = URI(url)
            val scheme = u.scheme ?: "https"
            val host = u.host ?: return ""
            "$scheme://$host"
        } catch (_: Exception) {
            ""
        }
    }

    private fun hostTag(url: String): String {
        val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
            .lowercase(Locale.ROOT)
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
        if (!url.startsWith("http", ignoreCase = true)) return
        try {
            synchronized(subtitleCallback) {
                subtitleCallback(SubtitleFile(label, url))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Subtitle emit failed ($label): ${e.message}")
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

        // Tải phụ đề song song từ 3 nguồn công khai không cần API key
        val subsJob = async(Dispatchers.IO) {
            runCatching { fetchKeylessSubtitles(target) }
                .onFailure { Log.w(TAG, "fetchKeylessSubtitles error: ${it.message}") }
                .getOrDefault(emptyList())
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

        // Gửi phụ đề ngay trước khi kiểm tra stream để ExoPlayer luôn nhận sớm
        sniffed.subs
            .filter { emittedSubs.add(it.url) }
            .take(WatchaConfig.MAX_WEB_SUBS)
            .forEach { sub ->
                safeEmitSub(subtitleCallback, normalizeSubLabel(sub.label, sub.url), sub.url)
            }

        val onlineSubs = withTimeoutOrNull(5_000L) { subsJob.await() }.orEmpty()
        onlineSubs.forEach { item ->
            if (emittedSubs.add(item.url)) safeEmitSub(subtitleCallback, item.label, item.url)
        }

        // Ưu tiên HLS/DASH trước MP4
        val orderedMedia = sniffed.media.sortedBy { m ->
            val u = m.url.lowercase(Locale.ROOT)
            when {
                u.contains(".m3u8") || u.contains("master.txt") || m.acceptHint.contains("mpegurl") -> 0
                u.contains(".mpd") || m.acceptHint.contains("dash+xml") -> 1
                else -> 2
            }
        }

        var emitted = 0
        val fallbacks = mutableListOf<Triple<CapturedMedia, ExtractorLinkType, LinkedHashMap<String, String>>>()

        for (item in orderedMedia) {
            if (emitted >= WatchaConfig.MAX_LINKS) break
            val type = detectType(item)
            when (val vr = verifyAndResolveHeaders(item, type)) {
                is VerifyResult.Ok -> {
                    emitLink(item, type, vr.headers, callback)
                    emitted++
                }
                is VerifyResult.Uncertain -> {
                    fallbacks.add(Triple(item, type, vr.headers))
                }
                VerifyResult.Rejected -> Unit
            }
        }

        // Nếu không link nào pass verify do CDN chặn kiểm tra sơ bộ (403/timeout), vẫn phát dự phòng
        if (emitted == 0) {
            for ((item, type, hdrs) in fallbacks) {
                if (emitted >= WatchaConfig.MAX_LINKS) break
                emitLink(item, type, hdrs, callback)
                emitted++
            }
        }

        // Trường hợp hiếm phụ đề vẫn chưa xong sau bước verify
        if (onlineSubs.isEmpty()) {
            withTimeoutOrNull(3_000L) { subsJob.await() }.orEmpty().forEach { item ->
                if (emittedSubs.add(item.url)) safeEmitSub(subtitleCallback, item.label, item.url)
            }
        }

        Log.i(TAG, "Done -> $emitted/${orderedMedia.size} playable links, ${emittedSubs.size} subs")
        emitted > 0
    }

    private fun detectType(item: CapturedMedia): ExtractorLinkType {
        val url = item.url
        val pathNoQuery = url.substringBefore('#').substringBefore('?')
        val isHls = pathNoQuery.endsWith(".m3u8", ignoreCase = true) ||
            url.contains(".m3u8?", ignoreCase = true) ||
            pathNoQuery.endsWith("master.txt", ignoreCase = true) ||
            pathNoQuery.endsWith("/playlist", ignoreCase = true) ||
            item.acceptHint.contains("mpegurl")
        val isDash = pathNoQuery.endsWith(".mpd", ignoreCase = true) ||
            url.contains(".mpd?", ignoreCase = true) ||
            item.acceptHint.contains("dash+xml")
        return when {
            isHls -> ExtractorLinkType.M3U8
            isDash -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
    }

    private suspend fun emitLink(
        item: CapturedMedia,
        type: ExtractorLinkType,
        headers: LinkedHashMap<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val kindLabel = when (type) {
            ExtractorLinkType.M3U8 -> "HLS"
            ExtractorLinkType.DASH -> "DASH"
            else -> "MP4"
        }
        Log.i(TAG, "Emitting $kindLabel: ${item.url} (ref=${headers["Referer"] ?: ""})")
        callback(
            newExtractorLink("Watcha", "Watcha · ${hostTag(item.url)} ($kindLabel)", item.url, type) {
                this.referer = headers["Referer"] ?: item.referer
                this.headers = headers
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private fun cookieFor(url: String): String {
        return runCatching { CookieManager.getInstance().getCookie(url).orEmpty().trim() }
            .getOrDefault("")
    }

    private suspend fun verifyAndResolveHeaders(
        item: CapturedMedia,
        type: ExtractorLinkType
    ): VerifyResult = withContext(Dispatchers.IO) {
        val url = item.url
        val ua = currentUa()
        val cookie = cookieFor(url)

        fun makeHeaders(ref: String, origin: String): LinkedHashMap<String, String> {
            val h = LinkedHashMap<String, String>()
            h["User-Agent"] = ua
            h["Accept-Language"] = "en-US,en;q=0.9"
            if (ref.startsWith("http", true)) h["Referer"] = ref
            if (origin.startsWith("http", true)) h["Origin"] = origin
            if (cookie.isNotBlank()) h["Cookie"] = cookie
            return h
        }

        val candidates = mutableListOf<LinkedHashMap<String, String>>()
        candidates.add(makeHeaders(item.referer, item.origin))
        if (item.origin.isNotBlank()) {
            candidates.add(makeHeaders(item.referer, ""))
        }
        val siteRef = "${WatchaConfig.SITE}/"
        if (!item.referer.equals(siteRef, ignoreCase = true)) {
            candidates.add(makeHeaders(siteRef, ""))
        }

        val expectedSig = when (type) {
            ExtractorLinkType.M3U8 -> "#EXTM3U"
            ExtractorLinkType.DASH -> "<MPD"
            else -> null
        }

        var sawHardReject = false
        for (hdrs in candidates) {
            val useRanges = if (expectedSig != null) listOf(true, false) else listOf(true)
            for (useRange in useRanges) {
                val res = runCatching {
                    val rb = Request.Builder().url(url).get().header("Accept", "*/*")
                    if (useRange) rb.header("Range", if (expectedSig != null) "bytes=0-4095" else "bytes=0-63")
                    for ((k, v) in hdrs) rb.header(k, v)
                    httpClient().newCall(rb.build()).execute().use { resp ->
                        val code = resp.code
                        if (code == 404 || code == 410) {
                            sawHardReject = true
                            return@use -404
                        }
                        if (code !in 200..299) {
                            Log.w(TAG, "Stream check HTTP $code (range=$useRange): ${url.take(110)}")
                            return@use code
                        }
                        val ctype = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                        val bodyBytes = runCatching {
                            val src = resp.body?.source() ?: return@runCatching ByteArray(0)
                            src.request(2048)
                            val n = minOf(src.buffer.size, 2048L).toInt()
                            src.buffer.snapshot(n).toByteArray()
                        }.getOrDefault(ByteArray(0))
                        val head = String(bodyBytes, Charsets.UTF_8).trimStart('\uFEFF').trimStart()
                        val headLow = head.lowercase(Locale.ROOT)

                        if (ctype.contains("text/html") || headLow.startsWith("<!doctype") || headLow.startsWith("<html")) {
                            Log.w(TAG, "Stream check got HTML: ${url.take(110)}")
                            sawHardReject = true
                            return@use -2
                        }
                        if (expectedSig != null) {
                            if (head.contains(expectedSig, ignoreCase = true) ||
                                ctype.contains("mpegurl") ||
                                ctype.contains("dash+xml")
                            ) {
                                return@use 200
                            }
                            if (bodyBytes.isNotEmpty()) {
                                Log.w(TAG, "Stream check missing $expectedSig: ${head.take(60)}")
                                return@use -3
                            }
                        }
                        200
                    }
                }.onFailure {
                    Log.w(TAG, "Stream check error: ${it.message}")
                }.getOrDefault(-1)

                if (res == 200) return@withContext VerifyResult.Ok(hdrs)
                if (res == 404 || res == -404) return@withContext VerifyResult.Rejected
                if (res == -2) break
                if (res != 400 && res != 403 && res != 416) break
            }
        }

        if (sawHardReject) VerifyResult.Rejected else VerifyResult.Uncertain(candidates.first())
    }

    private fun normalizeSubLabel(hint: String, url: String): String {
        val combined = "$hint $url".lowercase(Locale.ROOT)
        return when {
            Regex("""(?:^|[/_\-.\s])(vi|vie|vietnamese)(?:$|[/_\-.\s])""").containsMatchIn(combined) -> "Vietnamese"
            Regex("""(?:^|[/_\-.\s])(en|eng|english)(?:$|[/_\-.\s])""").containsMatchIn(combined) -> "English"
            hint.isNotBlank() -> hint.trim().take(24)
            else -> "Web"
        }
    }

    private suspend fun resolveTmdbMeta(target: WatchaConfig.Target): TmdbMeta? {
        val kind = if (target.isTv) "tv" else "movie"
        val url = "${WatchaConfig.TMDB_API}/$kind/${target.id}?api_key=${WatchaConfig.TMDB_KEY}&append_to_response=external_ids"
        return runCatching {
            val txt = app.get(url, timeout = 8L).text.trim()
            if (!txt.startsWith("{")) return@runCatching null
            val o = JSONObject(txt)
            val ext = o.optJSONObject("external_ids")
            val imdb = ext?.optString("imdb_id")?.takeIf { it.startsWith("tt") }
                ?: o.optString("imdb_id").takeIf { it.startsWith("tt") }
            val title = (o.optString("title").ifBlank { o.optString("name") }).trim().takeIf { it.isNotBlank() }
            val year = (o.optString("release_date").ifBlank { o.optString("first_air_date") })
                .take(4).toIntOrNull()
            TmdbMeta(imdb, title, year)
        }.onFailure {
            Log.w(TAG, "TMDB meta error: ${it.message}")
        }.getOrNull()
    }

    // ===== Phụ đề song song 3 nguồn không cần key: OpenSubtitles REST + Stremio + SubtitleCat =====
    private suspend fun fetchKeylessSubtitles(target: WatchaConfig.Target): List<SubItem> = coroutineScope {
        val meta = resolveTmdbMeta(target) ?: return@coroutineScope emptyList()
        Log.i(TAG, "Subs lookup imdb=${meta.imdbId} title=${meta.title} year=${meta.year}")

        val osRestJob = async { queryOpenSubsRest(target, meta) }
        val stremioJob = async { queryOpenSubsStremio(target, meta.imdbId) }
        val subCatJob = async { querySubtitleCat(target, meta.title, meta.year) }

        val all = awaitAll(osRestJob, stremioJob, subCatJob).flatten()
        val seen = HashSet<String>()
        val vi = all.filter { it.isVi && seen.add(it.url) }
        val en = all.filter { !it.isVi && seen.add(it.url) }
        Log.i(TAG, "Subs found vi=${vi.size} en=${en.size}")
        vi + en
    }

    private suspend fun queryOpenSubsRest(target: WatchaConfig.Target, meta: TmdbMeta): List<SubItem> {
        val s = target.season ?: 1
        val e = target.episode ?: 1
        // Bắt buộc đệm đủ 7 chữ số sau "tt" để tránh HTTP 302 làm mất User-Agent
        val imdbPadded = meta.imdbId?.removePrefix("tt")?.filter { it.isDigit() }
            ?.takeIf { it.isNotBlank() }?.padStart(7, '0')
        val restHeaders = mapOf("User-Agent" to REST_OS_UA, "X-User-Agent" to REST_OS_UA)
        val out = mutableListOf<SubItem>()

        for ((osLang, isVi, label) in listOf(
            Triple("vie", true, "Vietnamese (OS)"),
            Triple("eng", false, "English (OS)")
        )) {
            val urls = mutableListOf<String>()
            if (imdbPadded != null) {
                urls.add(
                    if (target.isTv) "https://rest.opensubtitles.org/search/episode-$e/imdbid-$imdbPadded/season-$s/sublanguageid-$osLang"
                    else "https://rest.opensubtitles.org/search/imdbid-$imdbPadded/sublanguageid-$osLang"
                )
            }
            if (!meta.title.isNullOrBlank()) {
                val q = URLEncoder.encode(meta.title, "UTF-8")
                urls.add(
                    if (target.isTv) "https://rest.opensubtitles.org/search/episode-$e/query-$q/season-$s/sublanguageid-$osLang"
                    else "https://rest.opensubtitles.org/search/query-$q/sublanguageid-$osLang"
                )
            }

            var added = 0
            for (u in urls) {
                if (added >= WatchaConfig.MAX_SUBS_PER_LANG) break
                runCatching {
                    val txt = app.get(u, headers = restHeaders, timeout = 8L).text.trim()
                    if (!txt.startsWith("[")) return@runCatching
                    val arr = JSONArray(txt)
                    for (i in 0 until arr.length()) {
                        if (added >= WatchaConfig.MAX_SUBS_PER_LANG) break
                        val o = arr.optJSONObject(i) ?: continue
                        val idFile = o.optString("IDSubtitleFile").trim()
                        if (idFile.isBlank()) continue
                        val dl = "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$idFile"
                        out.add(SubItem(isVi, label, dl))
                        added++
                    }
                }.onFailure {
                    Log.w(TAG, "OpenSubs REST [$osLang] error: ${it.message}")
                }
            }
        }
        return out
    }

    private suspend fun queryOpenSubsStremio(target: WatchaConfig.Target, imdbId: String?): List<SubItem> {
        if (imdbId.isNullOrBlank()) return emptyList()
        val s = target.season ?: 1
        val e = target.episode ?: 1
        val path = if (target.isTv) "series/$imdbId:$s:$e" else "movie/$imdbId"
        val vi = mutableListOf<SubItem>()
        val en = mutableListOf<SubItem>()

        runCatching {
            val txt = app.get("https://opensubtitles-v3.strem.io/subtitles/$path.json", timeout = 8L).text.trim()
            if (!txt.startsWith("{")) return@runCatching
            val arr = JSONObject(txt).optJSONArray("subtitles") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url").trim()
                if (!u.startsWith("http", ignoreCase = true)) continue
                val l = o.optString("lang").trim().lowercase(Locale.ROOT)
                when {
                    (l == "vie" || l == "vi") && vi.size < WatchaConfig.MAX_SUBS_PER_LANG ->
                        vi.add(SubItem(true, "Vietnamese (Stremio)", u))
                    (l == "eng" || l == "en") && en.size < WatchaConfig.MAX_SUBS_PER_LANG ->
                        en.add(SubItem(false, "English (Stremio)", u))
                }
                if (vi.size >= WatchaConfig.MAX_SUBS_PER_LANG && en.size >= WatchaConfig.MAX_SUBS_PER_LANG) break
            }
        }.onFailure {
            Log.w(TAG, "OpenSubs Stremio error: ${it.message}")
        }
        return vi + en
    }

    private suspend fun querySubtitleCat(target: WatchaConfig.Target, title: String?, year: Int?): List<SubItem> {
        val clean = title?.trim()?.takeIf { it.isNotBlank() } ?: return emptyList()
        val headers = mapOf(
            "User-Agent" to currentUa(),
            "Accept-Language" to "en-US,en;q=0.9"
        )
        val qText = buildString {
            append(clean)
            if (target.isTv && target.season != null && target.episode != null) {
                append(" S").append(target.season.toString().padStart(2, '0'))
                append("E").append(target.episode.toString().padStart(2, '0'))
            } else if (year != null) {
                append(" ").append(year)
            }
        }
        val wanted = clean.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
            .split(" ").filter { it.length > 1 }.toSet()

        val candidates = runCatching {
            val html = app.get(
                "$SUBCAT_BASE/index.php?search=${URLEncoder.encode(qText, "UTF-8")}",
                headers = headers,
                timeout = 8L
            ).text
            val doc = Jsoup.parse(html, SUBCAT_BASE)
            doc.select("table a[href*='/subs/'][href$='.html'], a[href*='/subs/'][href$='.html']")
                .mapNotNull { a ->
                    val href = a.absUrl("href").takeIf { it.startsWith(SUBCAT_BASE) } ?: return@mapNotNull null
                    val label = a.text().trim()
                    val norm = label.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                    var score = wanted.count { norm.contains(it) } * 10
                    if (wanted.isNotEmpty() && wanted.all { norm.contains(it) }) score += 25
                    if (year != null && label.contains(year.toString())) score += 20
                    if (target.isTv && target.season != null && target.episode != null) {
                        val compact = label.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "")
                        val se = "S${target.season.toString().padStart(2, '0')}E${target.episode.toString().padStart(2, '0')}"
                        if (compact.contains(se)) score += 40
                    }
                    if (score > 0) href to score else null
                }
                .distinctBy { it.first }
                .sortedByDescending { it.second }
                .take(2)
                .map { it.first }
        }.onFailure {
            Log.w(TAG, "SubtitleCat search error: ${it.message}")
        }.getOrDefault(emptyList())

        val vi = mutableListOf<SubItem>()
        val en = mutableListOf<SubItem>()
        for (page in candidates) {
            if (vi.size >= WatchaConfig.MAX_SUBS_PER_LANG && en.size >= WatchaConfig.MAX_SUBS_PER_LANG) break
            runCatching {
                val doc = Jsoup.parse(app.get(page, headers = headers, timeout = 8L).text, SUBCAT_BASE)
                for (entry in doc.select(".sub-single")) {
                    val code = entry.selectFirst("img.flag")?.attr("alt")?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    if (code != "vi" && code != "en") continue
                    val u = entry.selectFirst("a[href*='.srt']")?.absUrl("href") ?: continue
                    if (!u.startsWith(SUBCAT_BASE)) continue
                    if (code == "vi" && vi.size < WatchaConfig.MAX_SUBS_PER_LANG) {
                        vi.add(SubItem(true, "Vietnamese (SubCat)", u))
                    } else if (code == "en" && en.size < WatchaConfig.MAX_SUBS_PER_LANG) {
                        en.add(SubItem(false, "English (SubCat)", u))
                    }
                }
            }.onFailure {
                Log.w(TAG, "SubtitleCat page error: ${it.message}")
            }
        }
        return vi + en
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun sniffPage(pageUrl: String): Sniffed {
        val act = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
        val ctx = act ?: appContext ?: throw IllegalStateException("Context not initialized")
        val mediaMap = Collections.synchronizedMap(LinkedHashMap<String, CapturedMedia>())
        val subsMap = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val firstHit = CompletableDeferred<Unit>()
        val holder = AtomicReference<WebView?>(null)
        val currentPageRef = AtomicReference(pageUrl)
        val destroyed = AtomicBoolean(false)
        val main = Handler(Looper.getMainLooper())
        var tapTask: Runnable? = null

        fun recordMedia(
            rawUrl: String,
            referer: String = "",
            origin: String = "",
            acceptHint: String = "",
            forceMedia: Boolean = false
        ) {
            val u = rawUrl.trim()
            if (!u.startsWith("http", ignoreCase = true)) return
            if ((!forceMedia && !MEDIA_EXT_RE.containsMatchIn(u)) || JUNK_MEDIA_RE.containsMatchIn(u)) return
            val ref = referer.takeIf { it.startsWith("http", true) } ?: currentPageRef.get()
            // Chỉ giữ Origin khi request gốc thực sự gửi Origin (tránh tự bịa gây 403)
            val orig = origin.takeIf { it.startsWith("http", true) }.orEmpty()
            val isNew = synchronized(mediaMap) {
                if (!mediaMap.containsKey(u)) {
                    mediaMap[u] = CapturedMedia(u, ref, orig, acceptHint)
                    true
                } else {
                    false
                }
            }
            if (isNew) {
                Log.i(TAG, "Captured media: $u (ref=$ref, org=$orig)")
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

        val logCount = java.util.concurrent.atomic.AtomicInteger(0)
        val bridge = object {
            @JavascriptInterface
            fun onMedia(url: String?) {
                if (!url.isNullOrBlank()) recordMedia(url)
            }

            @JavascriptInterface
            fun onMediaForce(url: String?) {
                if (!url.isNullOrBlank()) recordMedia(url, forceMedia = true)
            }

            @JavascriptInterface
            fun onSub(url: String?, label: String?) {
                if (!url.isNullOrBlank()) recordSub(url, label.orEmpty())
            }

            @JavascriptInterface
            fun onLog(msg: String?) {
                if (!msg.isNullOrBlank() && logCount.incrementAndGet() <= 30) {
                    Log.i(TAG, "JS: $msg")
                }
            }
        }

        main.post {
            try {
                val wv = WebView(ctx).apply {
                    alpha = 0f
                    visibility = View.VISIBLE
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    isClickable = true
                }
                holder.set(wv)
                val s = wv.settings
                s.javaScriptEnabled = true
                s.domStorageEnabled = true
                s.databaseEnabled = true
                s.mediaPlaybackRequiresUserGesture = false
                s.loadsImagesAutomatically = true
                s.javaScriptCanOpenWindowsAutomatically = false
                s.setSupportMultipleWindows(false)
                s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                userAgent = s.userAgentString ?: userAgent

                val cookies = CookieManager.getInstance()
                cookies.setAcceptCookie(true)
                cookies.setAcceptThirdPartyCookies(wv, true)
                wv.addJavascriptInterface(bridge, "WatchaBridge")
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: Message?
                    ): Boolean = false
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        if (!url.isNullOrBlank() && url.startsWith("http", true)) {
                            currentPageRef.set(url)
                            if (!destroyed.get()) view?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url?.toString().orEmpty()
                        if (!u.startsWith("http", true)) return true
                        return BLOCKED_NAV_RE.containsMatchIn(u)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        val hdrs = request.requestHeaders.orEmpty()
                        val accept = hdrs.entries
                            .firstOrNull { it.key.equals("Accept", ignoreCase = true) }
                            ?.value?.lowercase(Locale.ROOT).orEmpty()
                        val range = hdrs.entries
                            .firstOrNull { it.key.equals("Range", ignoreCase = true) }
                            ?.value?.lowercase(Locale.ROOT).orEmpty()
                        val reqRef = hdrs.entries
                            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                            ?.value.orEmpty()
                        val reqOrigin = hdrs.entries
                            .firstOrNull { it.key.equals("Origin", ignoreCase = true) }
                            ?.value.orEmpty()

                        val isNotJunk = !JUNK_MEDIA_RE.containsMatchIn(u) &&
                            !u.contains("image.tmdb.org", true) &&
                            !u.contains("vercel", true) &&
                            !u.contains("fonts.g", true)

                        if (isNotJunk && range.startsWith("bytes=") && !u.contains(".json", true)) {
                            Log.i(TAG, "RANGE: $u (accept=$accept, ref=$reqRef)")
                            recordMedia(u, reqRef, reqOrigin, accept, forceMedia = true)
                        } else if (
                            isNotJunk &&
                            logCount.get() < 35 &&
                            Regex("""(?:m3u8|mpd|mp4|manifest|playlist|stream|proxy|embed|player|iframe|source|api/watch)""", RegexOption.IGNORE_CASE)
                                .containsMatchIn(u)
                        ) {
                            logCount.incrementAndGet()
                            Log.i(TAG, "NET: $u (accept=$accept)")
                        }

                        when {
                            accept.contains("mpegurl") || accept.contains("dash+xml") || accept.contains("video/") ->
                                recordMedia(u, reqRef, reqOrigin, accept, forceMedia = true)
                            MEDIA_EXT_RE.containsMatchIn(u) ->
                                recordMedia(u, reqRef, reqOrigin, accept)
                            accept.contains("text/vtt") || accept.contains("subrip") || SUB_EXT_RE.containsMatchIn(u) ->
                                recordSub(u)
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        Log.i(TAG, "onPageFinished: $url")
                        if (!destroyed.get()) view?.evaluateJavascript(SNIFF_HELPER_JS, null)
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

                // Gắn vào Activity ở chế độ tàng hình để Android 9 không đóng băng JS / iframe
                if (act != null) {
                    runCatching {
                        act.addContentView(wv, ViewGroup.LayoutParams(360, 240))
                    }
                }
                wv.loadUrl(pageUrl, mapOf("Referer" to "${WatchaConfig.SITE}/"))

                val task = object : Runnable {
                    override fun run() {
                        if (destroyed.get()) return
                        val cur = holder.get() ?: return
                        runCatching {
                            cur.evaluateJavascript(SNIFF_HELPER_JS, null)
                            val now = SystemClock.uptimeMillis()
                            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 180f, 120f, 0)
                            val up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, 180f, 120f, 0)
                            cur.dispatchTouchEvent(down)
                            cur.dispatchTouchEvent(up)
                            down.recycle()
                            up.recycle()
                        }
                        main.postDelayed(this, 2_500L)
                    }
                }
                tapTask = task
                main.postDelayed(task, 2_000L)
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

        destroyed.set(true)
        main.post {
            runCatching {
                tapTask?.let { main.removeCallbacks(it) }
                holder.get()?.apply {
                    (parent as? ViewGroup)?.removeView(this)
                    stopLoading()
                    removeJavascriptInterface("WatchaBridge")
                    loadUrl("about:blank")
                    removeAllViews()
                    destroy()
                }
            }
        }

        val mediaList = synchronized(mediaMap) { mediaMap.values.toList() }
        val subsList = synchronized(subsMap) { subsMap.entries.map { WebSub(it.key, it.value) } }
        return Sniffed(mediaList, subsList)
    }
}
