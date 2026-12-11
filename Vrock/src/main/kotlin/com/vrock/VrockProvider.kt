package com.vrock

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import android.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class VrockProvider : MainAPI() {
    override var mainUrl = "https://vidrock.net"
    override var name = "Vrock"
    override var lang = "en"
    override val hasMainPage = true
    override var hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val usesWebView = false

    private val tmdbApi = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private val tmdbKey = "c3d997893bf55c01f39f821b53781547"
    private val UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    private val PASS_PHRASE = "x7k9mPqT2rWvY8zA5bC3nF6hJ2lK4mN9"
    private val AES_KEY_HEX_CURRENT = hexToBytes("7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f")
    private val STREAM_UA = " "

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/all/week?api_key=$tmdbKey" to "Trending",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Popular Movies",
        "$tmdbApi/tv/popular?api_key=$tmdbKey" to "Popular TV"
    )

    private fun tmdbHeaders() = mapOf("User-Agent" to UA)
    private fun vrockHeaders() = mapOf(
        "User-Agent" to UA,
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/"
    )
    private fun streamHeaders() = mapOf(
        "User-Agent" to STREAM_UA,
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    // ============================================================
    // HOME PAGE
    // ============================================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ClipboardLogger.reset()
        val url = if (page > 1) "${request.data}&page=$page" else request.data
        val res = try {
            app.get(url, headers = tmdbHeaders()).parsedSafe<TmdbResponse>()
        } catch (_: Throwable) { null }
        val items = res?.results?.mapNotNull { it.toSearchResult() } ?: emptyList()
        val hasNext = (res?.totalPages ?: 1) > page
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    // ============================================================
    // SEARCH
    // ============================================================
    override suspend fun search(query: String): List<SearchResponse> {
        ClipboardLogger.reset()
        val url = "$tmdbApi/search/multi?api_key=$tmdbKey&query=${URLEncoder.encode(query, "UTF-8")}"
        val res = try {
            app.get(url, headers = tmdbHeaders()).parsedSafe<TmdbResponse>()
        } catch (_: Throwable) { null }
        return res?.results?.mapNotNull { it.toSearchResult() } ?: emptyList()
    }

    private fun TmdbItem.toSearchResult(): SearchResponse? {
        val tmdbId = id ?: return null
        val title = title ?: name ?: return null
        val isTv = when (mediaType) {
            "tv" -> true
            "movie" -> false
            else -> name != null && title == null
        }
        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()
        return if (isTv) {
            newTvSeriesSearchResponse(title, "$mainUrl/tv/$tmdbId", TvType.TvSeries) {
                this.posterUrl = poster; this.year = year
            }
        } else {
            newMovieSearchResponse(title, "$mainUrl/movie/$tmdbId", TvType.Movie) {
                this.posterUrl = poster; this.year = year
            }
        }
    }

    // ============================================================
    // LOAD METADATA
    // ============================================================
    override suspend fun load(url: String): LoadResponse? {
        val isTv = url.contains("/tv/")
        val tmdbId = Regex("""/(movie|tv)/(\d+)""").find(url)?.groupValues?.get(2) ?: return null
        val type = if (isTv) "tv" else "movie"
        val metaUrl = "$tmdbApi/$type/$tmdbId?api_key=$tmdbKey"
        val meta = try {
            app.get(metaUrl, headers = tmdbHeaders()).parsedSafe<TmdbDetail>()
        } catch (_: Throwable) { null }
        val title = meta?.title ?: meta?.name ?: "Unknown"
        val poster = meta?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val plot = meta?.overview
        val year = (meta?.releaseDate ?: meta?.firstAirDate)?.take(4)?.toIntOrNull()

        val episodes = mutableListOf<Episode>()
        if (isTv) {
            try {
                val seasonUrl = "$tmdbApi/tv/$tmdbId/season/1?api_key=$tmdbKey"
                val season = app.get(seasonUrl, headers = tmdbHeaders()).parsedSafe<TmdbSeason>()
                season?.episodes?.forEach { ep ->
                    val epNum = ep.episodeNumber ?: return@forEach
                    episodes.add(newEpisode("$mainUrl/tv/$tmdbId/1/$epNum") {
                        this.name = "Tập $epNum"; this.season = 1; this.episode = epNum
                    })
                }
            } catch (_: Throwable) {}
        }

        return if (isTv) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster; this.plot = plot; this.year = year
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster; this.plot = plot; this.year = year
            }
        }
    }

    // ============================================================
    // LOAD LINKS — VIDEO TRƯỚC, SUBTITLE SAU
    // ============================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("=== PLAY ===", "data=$data")

        val isTv = data.contains("/tv/")
        val tmdbId = Regex("""/(movie|tv)/(\d+)""").find(data)?.groupValues?.get(2) ?: return false
        val season = if (isTv) Regex("""/tv/\d+/(\d+)/""").find(data)?.groupValues?.get(1)?.toIntOrNull() else null
        val episode = if (isTv) Regex("""/tv/\d+/\d+/(\d+)""").find(data)?.groupValues?.get(1)?.toIntOrNull() else null

        // ============================================
        // BƯỚC 1: LOAD VIDEO TRƯỚC
        // ============================================
        var emitted = false
        try {
            val itemType = if (isTv) "tv" else "movie"
            val itemId = if (isTv && season != null && episode != null) "${tmdbId}_${season}_${episode}" else tmdbId
            val apiUrl = "$mainUrl/api/$itemType/$itemId"
            ClipboardLogger.logAndCopy("API", apiUrl)

            val json = app.get(apiUrl, headers = vrockHeaders()).text.let { JSONObject(it) }
            val serverNames = json.keys().asSequence().toList()

            for (key in serverNames) {
                val serverData = json.optJSONObject(key) ?: continue
                val rawUrl = serverData.optString("url", "")
                if (rawUrl.isBlank()) continue
                ClipboardLogger.logAndCopy("SERVER", "$key: ${rawUrl.take(40)}...")

                // Bước 1a: Thử giải mã với key hiện tại
                var candidateUrl: String? = tryDecrypt(rawUrl, AES_KEY_HEX_CURRENT, 12, 16)
                if (candidateUrl != null) {
                    ClipboardLogger.logAndCopy("DECRYPT", "✓ Thanh cong (key hien tai)")
                } else {
                    // Bước 1b: Fallback các key cũ
                    val attempts = listOf(
                        Triple(passphraseKey(), 16, 16),
                        Triple(passphraseKey(), 12, 16),
                        Triple(sha256(PASS_PHRASE), 12, 16),
                        Triple(sha256(PASS_PHRASE), 16, 16),
                        Triple(md5(PASS_PHRASE), 16, 16),
                        Triple(md5(PASS_PHRASE), 12, 16)
                    )
                    for ((keyBytes, ivLen, tagLen) in attempts) {
                        candidateUrl = tryDecrypt(rawUrl, keyBytes, ivLen, tagLen)
                        if (candidateUrl != null) {
                            ClipboardLogger.logAndCopy("DECRYPT", "✓ Legacy key=${keyBytes.size}b IV=$ivLen Tag=$tagLen")
                            break
                        }
                    }
                }

                // Bước 1c: Nếu vẫn null, thử ghép token vào pattern
                if (candidateUrl == null) {
                    val possiblePatterns = listOf(
                        "$mainUrl/api/stream/$key/$rawUrl",
                        "$mainUrl/api/stream/$rawUrl",
                        "https://cdn.vidrock.store/$key/$rawUrl",
                        "https://cdn.vidrock.store/$rawUrl",
                        "https://cdn.vidrock.store/playlist/$rawUrl",
                        "$mainUrl/stream/$rawUrl"
                    )
                    for (pattern in possiblePatterns) {
                        try {
                            val resp = app.get(pattern, headers = vrockHeaders())
                            if (resp.code in 200..299 && (resp.text.contains("#EXTM3U") || resp.text.contains(".m3u8"))) {
                                candidateUrl = pattern
                                ClipboardLogger.logAndCopy("PATTERN", "✓ $key -> $pattern")
                                break
                            }
                        } catch (_: Throwable) {}
                    }
                }

                if (candidateUrl == null) {
                    ClipboardLogger.logAndCopy("DECRYPT-FAIL", "$key không xử lý được")
                    continue
                }

                ClipboardLogger.logAndCopy("CANDIDATE", "$key -> ${candidateUrl.take(100)}")

                // === PHÂN LOẠI URL — thứ tự quan trọng ===
                when {
                    // 1. JSON playlist
                    candidateUrl.contains("cdn.vidrock.store/playlist/", true) -> {
                        try {
                            val playlistResp = app.get(candidateUrl, headers = vrockHeaders()).text
                            if (playlistResp.trimStart().startsWith("[")) {
                                val playlistArray = JSONArray(playlistResp)
                                for (i in 0 until playlistArray.length()) {
                                    val stream = playlistArray.optJSONObject(i) ?: continue
                                    val streamUrl = stream.optString("url", "")
                                    if (streamUrl.isBlank()) continue
                                    val quality = stream.optString("resolution", "?")
                                    callback(newExtractorLink(
                                        name, "$name • $key (${quality}p)", streamUrl, ExtractorLinkType.VIDEO
                                    ) {
                                        this.referer = "$mainUrl/"
                                        this.headers = streamHeaders()
                                    })
                                    emitted = true
                                }
                                ClipboardLogger.logAndCopy("JSON-PL", "✓ $key: ${playlistArray.length()} variants")
                            } else {
                                ClipboardLogger.logAndCopy("JSON-PL-FAIL", "$key không phải JSON")
                            }
                        } catch (t: Throwable) {
                            ClipboardLogger.logAndCopy("JSON-PL-ERR", "$key: ${t.message?.take(60)}")
                        }
                    }

                    // 2. M3U8
                    candidateUrl.contains(".m3u8", true) -> {
                        var ok = false
                        try {
                            val links = M3u8Helper.generateM3u8(
                                source = name,
                                streamUrl = candidateUrl,
                                referer = "$mainUrl/",
                                headers = streamHeaders()
                            )
                            if (links.isNotEmpty()) {
                                links.forEach { callback(it); emitted = true }
                                ok = true
                                ClipboardLogger.logAndCopy("HLS", "✓ $key: ${links.size} qualities")
                            }
                        } catch (t: Throwable) {
                            ClipboardLogger.logAndCopy("HLS-FAIL", "$key: ${t.message?.take(60)}")
                        }
                        if (!ok) {
                            callback(newExtractorLink(
                                name, "$name • $key", candidateUrl, ExtractorLinkType.M3U8
                            ) {
                                this.referer = "$mainUrl/"
                                this.headers = streamHeaders()
                            })
                            emitted = true
                            ClipboardLogger.logAndCopy("HLS-RAW", "✓ $key: emit raw")
                        }
                    }

                    // 3. MP4
                    candidateUrl.contains(".mp4", true) -> {
                        callback(newExtractorLink(
                            name, "$name • $key", candidateUrl, ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "$mainUrl/"
                            this.headers = streamHeaders()
                        })
                        emitted = true
                        ClipboardLogger.logAndCopy("MP4", "✓ $key")
                    }

                    // 4. Iframe
                    candidateUrl.startsWith("http") -> {
                        ClipboardLogger.logAndCopy("IFRAME", "Phát hiện iframe: ${candidateUrl.take(80)}")
                        val streamUrl = extractFromIframe(candidateUrl)
                        if (streamUrl != null) {
                            callback(newExtractorLink(
                                name, "$name • $key (Iframe)", streamUrl,
                                if (streamUrl.contains(".mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                            ) {
                                this.referer = "$mainUrl/"
                                this.headers = streamHeaders()
                            })
                            emitted = true
                            ClipboardLogger.logAndCopy("IFRAME-OK", "✓ $key")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("API-ERR", "${e.message?.take(80)}")
        }

        if (!emitted) {
            ClipboardLogger.logAndCopy("LINKS", "❌ Không có stream nào")
            return false
        }

        // ============================================
        // BƯỚC 2: SUBTITLE SAU (fail-safe)
        // ============================================
        try {
            var title: String? = null
            var year: Int? = null
            try {
                val type = if (isTv) "tv" else "movie"
                val meta = app.get("$tmdbApi/$type/$tmdbId?api_key=$tmdbKey", headers = tmdbHeaders()).parsedSafe<TmdbDetail>()
                title = meta?.title ?: meta?.name
                year = (meta?.releaseDate ?: meta?.firstAirDate)?.take(4)?.toIntOrNull()
            } catch (_: Throwable) {}

            withTimeoutOrNull(20_000L) {
                VrockSubtitleFetcher.fetchSubtitles(
                    title = title,
                    year = year,
                    tmdbId = tmdbId,
                    season = season,
                    episode = episode,
                    subtitleCallback = subtitleCallback
                )
            }
        } catch (e: Throwable) {
            ClipboardLogger.logAndCopy("SUBS-FAIL", "Subtitle failed (video vẫn OK): ${e.message?.take(80)}")
        }

        return true
    }

    // ============================================================
    // HÀM HỖ TRỢ GIẢI MÃ
    // ============================================================
    private fun passphraseKey(): ByteArray = PASS_PHRASE.toByteArray(Charsets.UTF_8)

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
        }

    private fun sha256(s: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))

    private fun md5(s: String): ByteArray =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))

    private fun tryDecrypt(encryptedBase64: String, keyBytes: ByteArray, ivLen: Int, tagLen: Int): String? {
        return try {
            val normalized = encryptedBase64
                .replace('-', '+')
                .replace('_', '/')
                .let { if (it.length % 4 != 0) it + "=".repeat(4 - it.length % 4) else it }
            val data = Base64.decode(normalized, Base64.DEFAULT)
            if (data.size < ivLen + tagLen) return null

            val iv = data.copyOfRange(0, ivLen)
            val tag = if (tagLen > 0) data.copyOfRange(data.size - tagLen, data.size) else ByteArray(0)
            val ciphertext = data.copyOfRange(ivLen, data.size - tagLen)
            if (tagLen > 0 && ciphertext.isEmpty()) return null

            val cipher = if (tagLen > 0) Cipher.getInstance("AES/GCM/NoPadding") else Cipher.getInstance("AES/CBC/PKCS5Padding")
            val spec = if (tagLen > 0) GCMParameterSpec(128, iv) else IvParameterSpec(iv)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), spec)

            val combined = if (tagLen > 0) ciphertext + tag else ciphertext
            val decrypted = cipher.doFinal(combined)
            val result = String(decrypted, Charsets.UTF_8)
            if (result.startsWith("http")) result else null
        } catch (_: Exception) { null }
    }

    // ============================================================
    // TRÍCH XUẤT TỪ IFRAME BẰNG WEBVIEW
    // ============================================================
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractFromIframe(iframeUrl: String): String? {
        val activity: Activity = CommonActivity.activity ?: return null
        return suspendCoroutine { cont ->
            val main = Handler(Looper.getMainLooper())
            var foundUrl: String? = null
            val done = java.util.concurrent.atomic.AtomicBoolean(false)

            main.post {
                try {
                    val webView = WebView(activity).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            userAgentString = UA
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        }
                        setBackgroundColor(0xFF000000.toInt())
                    }
                    val overlay = FrameLayout(activity).apply {
                        setBackgroundColor(0xE6000000.toInt())
                        addView(webView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                        addView(ProgressBar(activity).apply {
                            isIndeterminate = true
                            layoutParams = FrameLayout.LayoutParams(80, 80).apply { gravity = Gravity.CENTER }
                        })
                    }
                    (activity.window.decorView as? ViewGroup)?.addView(overlay)

                    fun closeAndResume(result: String?) {
                        if (!done.compareAndSet(false, true)) return
                        main.post {
                            try { (overlay.parent as? ViewGroup)?.removeView(overlay) } catch (_: Throwable) {}
                            try { webView.stopLoading(); webView.destroy() } catch (_: Throwable) {}
                            try { cont.resume(result) } catch (_: Throwable) {}
                        }
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val url = request?.url?.toString() ?: return null
                            if (url.contains(".m3u8", true) || url.contains(".mp4", true)) {
                                foundUrl = url
                                ClipboardLogger.logAndCopy("IFRAME-EXTRACT", "Tìm thấy stream: ${url.take(100)}")
                                closeAndResume(url)
                            }
                            return null
                        }
                        override fun onPageFinished(view: WebView?, url: String?) {
                            view?.evaluateJavascript("""
                                (function(){
                                    var sels=['button[aria-label*="lay" i]','.jw-bigplay','.vjs-big-play-button','#play','video'];
                                    function clickAll(){
                                        sels.forEach(function(s){
                                            document.querySelectorAll(s).forEach(function(el){
                                                try{
                                                    if(el.tagName==='VIDEO'){el.muted=true;el.play().catch(function(){});}
                                                    else el.click();
                                                }catch(e){}
                                            });
                                        });
                                    }
                                    clickAll();setTimeout(clickAll,1500);setTimeout(clickAll,3000);
                                })();
                            """.trimIndent(), null)
                        }
                    }

                    webView.loadUrl(iframeUrl)
                    main.postDelayed({ if (foundUrl == null) closeAndResume(null) }, 15_000L)
                } catch (t: Throwable) {
                    try { cont.resume(null) } catch (_: Throwable) {}
                }
            }
        }
    }

    // ============================================================
    // TMDB Data Classes
    // ============================================================
    data class TmdbResponse(
        val results: List<TmdbItem>?,
        @com.fasterxml.jackson.annotation.JsonProperty("total_pages") val totalPages: Int?
    )
    data class TmdbItem(
        val id: Int?, val title: String?, val name: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("media_type") val mediaType: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("poster_path") val posterPath: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("release_date") val releaseDate: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("first_air_date") val firstAirDate: String?
    )
    data class TmdbDetail(
        val id: Int?, val title: String?, val name: String?, val overview: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("poster_path") val posterPath: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("release_date") val releaseDate: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("first_air_date") val firstAirDate: String?
    )
    data class TmdbSeason(val episodes: List<TmdbEpisode>?)
    data class TmdbEpisode(
        @com.fasterxml.jackson.annotation.JsonProperty("episode_number") val episodeNumber: Int?
    )
}
