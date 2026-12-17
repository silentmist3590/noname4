package com.lagradost

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

private object VegaLog {
    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        val fullMsg = if (throwable != null) "[$tag] $msg ➔ ${throwable.message}" else "[$tag] $msg"
        android.util.Log.e("VegaPlugin", fullMsg)
        runCatching {
            val ctx = CommonActivity.activity ?: return@runCatching
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("VegaPlugin_ErrorLog", fullMsg))
        }
    }
}

class VegaProvider : MainAPI() {
    override var mainUrl = "https://vegamoviee.co.in"
    override var name = "Vega"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Recent Updates",
        "$mainUrl/page/%d/" to "All Movies",
        "$mainUrl/web-series/" to "Web Series",
        "$mainUrl/dual-audio/" to "Dual Audio"
    )

    private suspend fun fetchWithCFBypass(url: String): Document? {
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Referer" to mainUrl
        )

        val response = runCatching { app.get(url, headers = headers, timeout = 20) }.getOrNull()
        if (response != null && response.text.length > 1000) {
            return org.jsoup.Jsoup.parse(response.text, url)
        }

        return CloudflareHelper.webViewFetch(url, mainUrl)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = if (page == 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
            val doc = fetchWithCFBypass(url) ?: throw Exception("Fetch failed")
            val items = parseList(doc)
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Exception) {
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun parseList(doc: Document): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        doc.select("a").forEach { a ->
            val href = a.attr("abs:href")
            if (!href.endsWith(".html") || href.contains("/page/")) return@forEach
            
            val title = a.attr("title").ifBlank { a.text() }.trim()
            if (title.length < 5) return@forEach
            
            val img = a.selectFirst("img")?.absUrl("src") ?: ""
            if (img.isBlank()) return@forEach

            items.add(newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = img
            })
        }
        return items.distinctBy { it.url }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = fetchWithCFBypass("$mainUrl/?s=$encoded/") ?: return emptyList()
        return parseList(doc)
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetchWithCFBypass(url) ?: return null
        val title = doc.selectFirst("h1")?.text() ?: return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    // ✅ PHẦN QUAN TRỌNG: INTERCEPTOR CẢI TIẾN VỚI JS HOOK
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun interceptVideoUrl(url: String, referer: String): String? {
        val ctx = CommonActivity.activity ?: return null
        return suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                var wv: WebView? = null
                val finished = AtomicBoolean(false)

                fun finish(result: String?) {
                    if (!finished.compareAndSet(false, true)) return
                    handler.post {
                        runCatching {
                            wv?.let {
                                it.stopLoading()
                                (it.parent as? ViewGroup)?.removeView(it)
                                it.destroy()
                            }
                        }
                    }
                    if (!cont.isCompleted) cont.resume(result)
                }

                // JS Hook để ép PlayerJS hoặc thẻ Video nhả link qua Console
                val hookJs = """
                    (function() {
                        var check = function() {
                            // 1. Hook PlayerJS API
                            var p = window.player || window.pjs || window.playerjs;
                            if (p && typeof p.api === 'function') {
                                var file = p.api('file');
                                if (file) console.log('VEGA_HOOK:' + file);
                            }
                            // 2. Hook thẻ video trực tiếp
                            var v = document.querySelector('video');
                            if (v && v.src && v.src.startsWith('http')) console.log('VEGA_HOOK:' + v.src);
                        };
                        setInterval(check, 1000);
                        // Tự động nhấn play nếu cần
                        var btn = document.querySelector('.play-button, .vjs-play-control, [class*="play"]');
                        if (btn) btn.click();
                    })();
                """.trimIndent()

                try {
                    wv = WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                                val msg = cm?.message() ?: ""
                                if (msg.startsWith("VEGA_HOOK:")) {
                                    finish(msg.removePrefix("VEGA_HOOK:"))
                                    return true
                                }
                                return super.onConsoleMessage(cm)
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? {
                                val u = r?.url?.toString() ?: ""
                                if (u.contains(".m3u8") || (u.contains(".mp4") && !u.contains("blank.mp4"))) {
                                    finish(u)
                                }
                                return super.shouldInterceptRequest(v, r)
                            }
                            override fun onPageFinished(v: WebView?, u: String?) {
                                v?.evaluateJavascript(hookJs, null)
                            }
                        }
                    }
                    
                    CommonActivity.activity?.addContentView(wv, ViewGroup.LayoutParams(1, 1))
                    handler.postDelayed({ finish(null) }, 25000) // Timeout 25s
                    wv.loadUrl(url, mapOf("Referer" to referer))
                } catch (e: Throwable) { finish(null) }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchWithCFBypass(data) ?: return false
        
        // Tìm IMDb ID từ module player (đặc trưng của site geffe448mik)
        val imdbId = doc.selectFirst("#video-player-module")?.attr("data-videoid")
            ?: Regex("""tt\d{7,10}""").find(doc.html())?.value

        if (!imdbId.isNullOrBlank()) {
            val targetServer = "https://geffe448mik.com/play/$imdbId"
            
            // 1. Thử Extractor mặc định
            if (loadExtractor(targetServer, mainUrl, subtitleCallback, callback)) return true
            
            // 2. Kích hoạt JS Hook Interceptor nếu extractor thất bại
            val intercepted = interceptVideoUrl(targetServer, mainUrl)
            if (!intercepted.isNullOrBlank()) {
                callback(newExtractorLink(name, "Geffe Server", intercepted, ExtractorLinkType.M3U8) {
                    referer = targetServer
                    quality = 1080
                })
                return true
            }
        }
        return false
    }
}
