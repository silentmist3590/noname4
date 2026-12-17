package com.lagradost

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CommonActivity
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

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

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
            "User-Agent" to DESKTOP_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,vi;q=0.8",
            "Referer" to mainUrl
        )

        val response = runCatching { app.get(url, headers = headers, timeout = 20) }.getOrNull()
        if (response != null) {
            val html = response.text
            if (html.length > 1000 && !CloudflareHelper.isBlockPage(html)) {
                return org.jsoup.Jsoup.parse(html, url)
            }
        }

        val doc = CloudflareHelper.webViewFetch(url, mainUrl)
        if (doc != null) return doc

        val mobileHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 13; SM-S908B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,vi;q=0.8",
            "Referer" to mainUrl
        )
        val lastResort = runCatching { app.get(url, headers = mobileHeaders, timeout = 20) }.getOrNull()

        return if (lastResort != null && lastResort.text.length > 1000 && !CloudflareHelper.isBlockPage(lastResort.text)) {
            org.jsoup.Jsoup.parse(lastResort.text, url)
        } else {
            VegaLog.e("Fetch", "All bypass methods failed for: $url")
            null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val baseUrl = request.data.trimEnd('/')
            val url = if (page == 1) {
                if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            } else {
                "$baseUrl/page/$page/"
            }

            val doc = fetchWithCFBypass(url) ?: throw Exception("Failed to fetch document for: $url")
            val items = parseList(doc, isSearch = false)
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Exception) {
            VegaLog.e("getMainPage", "Failed to load ${request.name} page $page", e)
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun parseList(doc: Document, isSearch: Boolean = false): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        val seenUrls = HashSet<String>()

        doc.select("a").forEach { a ->
            val href = a.attr("abs:href")
            if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
            if (href.contains(Regex("""/page/|/category/|/tag/|/author/|join-telegram""", RegexOption.IGNORE_CASE))) return@forEach

            val isValidPost = if (isSearch) {
                href.startsWith(mainUrl) && href.count { it == '/' } >= 3
            } else {
                href.contains(Regex("""/\d+-""")) || href.endsWith(".html")
            }

            if (!isValidPost) return@forEach

            val img = a.selectFirst("img")
            val style = a.attr("style")
            var poster = ""
            if (img != null) {
                poster = img.absUrl("src").ifBlank { img.absUrl("data-src") }.ifBlank { img.absUrl("data-original") }
            } else if (style.contains("background-image", true)) {
                val urlMatch = Regex("""url\(['"]?([^'"]+)['"]?\)""").find(style)
                if (urlMatch != null) {
                    poster = urlMatch.groupValues[1]
                    if (!poster.startsWith("http")) poster = "$mainUrl$poster"
                }
            }

            if (poster.isBlank() || !poster.startsWith("http")) return@forEach

            val title = a.attr("title").trim().ifBlank {
                a.selectFirst("h2, h3, h4, .title, .movie-title, .entry-title")?.text()?.trim() ?: a.text().trim()
            }

            val minTitleLength = if (isSearch) 3 else 8
            if (title.isBlank() || title.length < minTitleLength) return@forEach

            val year = Regex("""\b(19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()
            val isTv = title.contains(Regex("""Season|Episode|S\d{2}|Web Series""", RegexOption.IGNORE_CASE)) || href.contains("web-series")

            if (isTv) {
                items.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                })
            } else {
                items.add(newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                })
            }
            seenUrls.add(href)
        }
        return items.distinctBy { it.url }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "$mainUrl/?s=$encoded"
            val doc = fetchWithCFBypass(searchUrl) ?: return emptyList()
            parseList(doc, isSearch = true)
        } catch (e: Exception) {
            VegaLog.e("search", "Search failed for query: $query", e)
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = fetchWithCFBypass(url) ?: return null
            val title = doc.selectFirst("h1, .entry-title, .movie-title")?.text()?.trim() ?: return null

            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".post-thumbnail img, .movie-poster img, .wp-post-image")?.absUrl("src")

            val description = doc.selectFirst("meta[name=description]")?.attr("content")
                ?: doc.selectFirst(".entry-content, .movie-description, .synopsis, .summary")?.text()?.trim()

            val year = Regex("""\b(19|20)\d{2}\b""").find(doc.text())?.value?.toIntOrNull()

            val isTv = url.contains("web-series", true) ||
                doc.select("a").count { it.text().contains(Regex("""(E\d+|Episode|Tập|Season|S\d{2})""", RegexOption.IGNORE_CASE)) } > 2

            if (isTv) {
                val eps = mutableListOf<Episode>()
                val seen = HashSet<String>()
                doc.select(".entry-content a, .server a, .btn-play").forEach { a ->
                    val epUrl = a.attr("abs:href")
                    val epName = a.text().trim()
                    if (epUrl.isNotBlank() && seen.add(epUrl) && epName.contains(Regex("""\d+p|Download|Server|Episode""", RegexOption.IGNORE_CASE))) {
                        eps.add(newEpisode(epUrl) {
                            this.name = epName.ifBlank { "Episode ${eps.size + 1}" }
                            this.episode = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull() ?: (eps.size + 1)
                        })
                    }
                }
                if (eps.isEmpty()) eps.add(newEpisode(url) { this.name = "Episode 1"; this.episode = 1 })

                newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                }
            } else {
                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                }
            }
        } catch (e: Exception) {
            VegaLog.e("load", "Failed to load details for: $url", e)
            null
        }
    }

    // ✅ NETWORK INTERCEPTOR — sửa lỗi:
    //  - WebView phải attach thật vào decorView và có kích thước (nhiều player không chạy nếu view 1x1)
    //  - Bắt cả main-frame navigation (isForMainFrame) lẫn sub-resource .m3u8/.mp4
    //  - Bắt m3u8 nhúng trong HTML player (regex) nếu player không gọi mạng kịp
    //  - removeCallbacks(watchdog) khi finish; kiểm tra cont.isActive trước khi resume
    //  - Referer thực sự được gửi bằng cách load trang referer trước (header loadUrl bị bỏ qua ở nhiều bản WebView)
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun interceptVideoUrl(url: String, referer: String): String? {
        val ctx = CommonActivity.activity ?: return null
        if (ctx.isFinishing) return null

        return suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            val finished = AtomicBoolean(false)
            var wv: WebView? = null
            var watchdog: Runnable? = null

            fun finish(result: String?) {
                if (!finished.compareAndSet(false, true)) return
                watchdog?.let { handler.removeCallbacks(it) }
                handler.post {
                    runCatching {
                        wv?.let {
                            (it.parent as? ViewGroup)?.removeView(it)
                            it.stopLoading()
                            it.destroy()
                        }
                    }
                }
                if (cont.isActive) cont.resume(result)
            }

            cont.invokeOnCancellation { finish(null) }

            handler.post {
                try {
                    val root = (ctx.window?.decorView as? ViewGroup)
                        ?: ctx.findViewById<ViewGroup>(android.R.id.content)
                        ?: throw IllegalStateException("No root view")

                    wv = WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.userAgentString = DESKTOP_UA
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        settings.loadsImagesAutomatically = false
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        alpha = 0.01f
                        visibility = View.VISIBLE
                    }
                    root.addView(
                        wv,
                        ViewGroup.LayoutParams(320, 180)
                    )

                    wv?.webViewClient = object : WebViewClient() {
                        private fun tryCapture(u: String?) {
                            val s = u ?: return
                            if (s.contains(".m3u8", true) || s.contains(".mp4", true)) {
                                finish(s)
                            }
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            tryCapture(request?.url?.toString())
                            return super.shouldInterceptRequest(view, request)
                        }

                        @Deprecated("deprecated")
                        override fun shouldInterceptRequest(view: WebView?, u: String?): WebResourceResponse? {
                            tryCapture(u)
                            return super.shouldInterceptRequest(view, u)
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            tryCapture(request?.url?.toString())
                            return false
                        }

                        override fun onPageStarted(view: WebView?, u: String?, favicon: Bitmap?) {
                            super.onPageStarted(view, u, favicon)
                            tryCapture(u)
                        }

                        override fun onPageFinished(view: WebView?, u: String?) {
                            super.onPageFinished(view, u)
                            // Bơm Referer vào document để các script player dùng khi gọi API
                            val inject = """
                                (function(){
                                  try{
                                    var m=document.createElement('meta');
                                    m.name='referrer';m.content='$referer';
                                    document.head && document.head.appendChild(m);
                                  }catch(e){}
                                  function clickAll(){
                                    var sels=['.play-button','.vjs-big-play-button','.btn-play','.plyr__control--overlaid',
                                              '.jw-icon-display','[class*="play" i]','button'];
                                    sels.forEach(function(s){
                                      try{ document.querySelectorAll(s).forEach(function(b){ try{b.click()}catch(e){} }); }catch(e){}
                                    });
                                    try{
                                      var v=document.querySelector('video');
                                      if(v){ v.muted=true; v.play().catch(function(){}); }
                                    }catch(e){}
                                  }
                                  clickAll(); setTimeout(clickAll,1500); setTimeout(clickAll,3500);
                                })();
                            """.trimIndent()
                            view?.evaluateJavascript(inject) { _ ->
                                // Quét HTML tìm link m3u8 nhúng nếu player không gọi mạng
                                view.evaluateJavascript(
                                    "(function(){return document.documentElement.outerHTML;})()"
                                ) { html ->
                                    val cleaned = html
                                        ?.replace("\\/", "/")
                                        ?.replace("\\u0026", "&")
                                        ?: ""
                                    val m = Regex("""https?:[^"'\s\\]+?\.m3u8[^"'\s\\]*""").find(cleaned)
                                    if (m != null) finish(m.value)
                                }
                            }
                        }
                    }

                    // Load referer trước để document.referrer / cookie được set đúng origin
                    if (referer.isNotBlank() && referer.startsWith("http")) {
                        wv?.loadUrl(referer, mapOf("User-Agent" to DESKTOP_UA))
                        handler.postDelayed({
                            runCatching { wv?.loadUrl(url, mapOf("User-Agent" to DESKTOP_UA, "Referer" to referer)) }
                        }, 800)
                    } else {
                        wv?.loadUrl(url, mapOf("User-Agent" to DESKTOP_UA))
                    }

                    watchdog = Runnable { finish(null) }
                    handler.postDelayed(watchdog!!, 30_000)
                } catch (e: Throwable) {
                    VegaLog.e("intercept", "WebView setup failed", e)
                    finish(null)
                }
            }
        }
    }

    // Trích xuất m3u8 nhúng trong HTML của player (fallback khi WebView thất bại)
    private suspend fun scrapePlayerHtml(url: String, referer: String): String? {
        return try {
            val res = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to referer,
                    "Accept" to "*/*"
                ),
                timeout = 15
            )
            val html = res.text.replace("\\/", "/").replace("\\u0026", "&")
            Regex("""https?:[^"'\s\\]+?\.m3u8[^"'\s\\]*""").find(html)?.value
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            var emitted = false
            val doc = fetchWithCFBypass(data) ?: return false
            val logBuilder = StringBuilder()

            val imdbId = doc.selectFirst("#video-player-module")?.attr("data-videoid")

            if (!imdbId.isNullOrBlank()) {
                logBuilder.append("🎯 Found IMDb ID: $imdbId\n")
                val targetServer = "https://geffe448mik.com/play/$imdbId"
                logBuilder.append("   - Target server: $targetServer\n")

                // 1. Extractor chuẩn của CloudStream — referer PHẢI là trang nguồn, không phải chính target
                if (loadExtractor(targetServer, data, subtitleCallback, callback)) {
                    logBuilder.append("   ✅ Extractor succeeded\n")
                    emitted = true
                }

                // 2. Thử scrape HTML player (nhanh, không cần WebView)
                if (!emitted) {
                    val scraped = scrapePlayerHtml(targetServer, mainUrl)
                    if (!scraped.isNullOrBlank()) {
                        logBuilder.append("   🎉 Scraped m3u8: $scraped\n")
                        callback(newExtractorLink(name, "Geffe Scraped", scraped, ExtractorLinkType.M3U8) {
                            referer = targetServer
                            headers = mapOf("User-Agent" to DESKTOP_UA)
                        })
                        emitted = true
                    }
                }

                // 3. Cuối cùng mới dùng WebView interceptor
                if (!emitted) {
                    logBuilder.append("   - Extractor & scrape failed. Launching WebView network interceptor...\n")
                    val interceptedUrl = interceptVideoUrl(targetServer, mainUrl)

                    if (!interceptedUrl.isNullOrBlank()) {
                        logBuilder.append("   🎉 Intercepted video URL: $interceptedUrl\n")
                        callback(newExtractorLink(name, "Geffe Intercepted", interceptedUrl, ExtractorLinkType.M3U8) {
                            referer = targetServer
                            headers = mapOf("User-Agent" to DESKTOP_UA)
                            quality = 1080
                        })
                        emitted = true
                    } else {
                        logBuilder.append("   ❌ WebView interceptor timed out or found no video URL.\n")
                    }
                }
            } else {
                logBuilder.append("⚠️ IMDb ID not found\n")
            }

            // Fallback: Quét iframe khác trên trang
            if (!emitted) {
                doc.select("iframe").forEach { iframe ->
                    val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                    if (src.isNotBlank() && src.startsWith("http") && !src.contains("neodrive", true)) {
                        if (loadExtractor(src, data, subtitleCallback, callback)) emitted = true
                    }
                }
            }

            if (emitted) {
                VegaLog.e("loadLinks", "✅ Success for: $data\n\n$logBuilder")
            } else {
                VegaLog.e("loadLinks", "❌ No links emitted for: $data\n\n$logBuilder")
            }

            emitted
        } catch (e: Exception) {
            VegaLog.e("loadLinks", "Critical failure for: $data", e)
            false
        }
    }
}
