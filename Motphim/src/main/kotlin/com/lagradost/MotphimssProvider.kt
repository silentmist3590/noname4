package com.lagradost

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/* ================= LOG + CLIPBOARD ================= */
private object MotLog {
    private var last = ""
    fun log(tag: String, msg: String) {
        last = "[$tag] $msg"
        android.util.Log.e("Motphimss", last)
        runCatching {
            val ctx = CloudflareHelper.appContext ?: return
            val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("MotphimssLog", last))
        }
    }
}

class MotphimssProvider : MainAPI() {
    override var mainUrl = "https://motphimss.com"
    override var name = "Motphimss"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "vi"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "$mainUrl/phim/page/%d/" to "Phim mới cập nhật",
        "$mainUrl/the-loai/hanh-dong/page/%d/" to "Hành động",
        "$mainUrl/the-loai/kinh-dien/page/%d/" to "Kinh điển",
        "$mainUrl/the-loai/tinh-cam/page/%d/" to "Tình cảm",
        "$mainUrl/quoc-gia/han-quoc/page/%d/" to "Phim Hàn Quốc"
    )

    @Volatile private var cfSolved = false

    /* ============ 1. PHÁT HIỆN TRANG CHẶN CLOUDFLARE ============ */
    private fun isBlockPage(html: String): Boolean {
        val h = html.take(4000)
        return h.contains("Attention Required", true) ||
            h.contains("Just a moment", true) ||
            h.contains("cf_chl", true) ||
            h.contains("Verify you are human", true) ||
            h.contains("Sorry, you have been blocked", true) ||
            h.contains("Enable JavaScript and cookies", true) ||
            h.contains("challenge-platform", true)
    }

    /* ============ 2. FETCHER: HTTP nhanh -> WebView giải CF ============ */
    private suspend fun fetchHtml(url: String, referer: String = "$mainUrl/"): Document? {
        // --- Fast path: dùng cookie cf_clearance đã lưu ---
        if (cfSolved || !CloudflareHelper.getCookies().isNullOrBlank()) {
            val fast = runCatching {
                app.get(url, headers = CloudflareHelper.headersOf(referer), timeout = 25).text
            }.getOrNull()
            if (fast != null && fast.length > 1500 && !isBlockPage(fast)) {
                MotLog.log("HTTP", "OK len=${fast.length}")
                return Jsoup.parse(fast, url)
            }
            cfSolved = false
            MotLog.log("HTTP", "Blocked/empty -> WebView")
        }
        // --- Slow path: mở WebView thật để Cloudflare tự giải ---
        val html = webViewFetch(url, referer) ?: return null
        return Jsoup.parse(html, url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun webViewFetch(url: String, referer: String): String? =
        suspendCancellableCoroutine { cont ->
            val ctx = CloudflareHelper.appContext
            if (ctx == null) {
                MotLog.log("WV", "no context")
                cont.resume(null)
                return@suspendCancellableCoroutine
            }
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                var wv: WebView? = null
                val finished = AtomicBoolean(false)
                var probes = 0
                fun persist() {
                    runCatching {
                        val ck = CookieManager.getInstance().getCookie(mainUrl)
                        if (!ck.isNullOrBlank()) {
                            CloudflareHelper.saveCookies(ck)
                            cfSolved = true
                        }
                        CookieManager.getInstance().flush()
                    }
                }
                fun finish(html: String?) {
                    if (!finished.compareAndSet(false, true)) return
                    persist()
                    handler.post {
                        runCatching {
                            wv?.let {
                                it.stopLoading()
                                (it.parent as? ViewGroup)?.removeView(it)
                                it.destroy()
                            }
                        }
                    }
                    MotLog.log("WV", if (html != null) "OK len=${html.length}" else "TIMEOUT/FAIL")
                    if (!cont.isCompleted) cont.resume(html)
                }
                val watchdog = Runnable { finish(null) }
                handler.postDelayed(watchdog, 45_000)
                try {
                    CookieManager.getInstance().setAcceptCookie(true)
                    wv = WebView(CommonActivity.activity ?: ctx).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            loadWithOverviewMode = true
                            useWideViewPort = true
                            mediaPlaybackRequiresUserGesture = false
                            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        }
                        runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) }
                    }
                    runCatching {
                        (CommonActivity.activity)?.addContentView(
                            wv, ViewGroup.LayoutParams(1080, 1920)
                        )
                    }
                    val probeJs = """(function(){
                        var t=document.title||'';
                        var b=document.body?(document.body.innerText||'').slice(0,300):'';
                        var n=document.body?document.body.children.length:0;
                        return t+'\u0001'+b+'\u0001'+n;
                    })()"""
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, u: String?) {
                            fun step() {
                                probes++
                                view?.evaluateJavascript(probeJs) { raw ->
                                    val s = raw?.trim()?.removeSurrounding("\"")?.replace("\\n", " ") ?: ""
                                    val parts = s.split('\u0001')
                                    val title = parts.getOrElse(0) { "" }
                                    val body = parts.getOrElse(1) { "" }
                                    val kids = parts.getOrElse(2) { "0" }.toIntOrNull() ?: 0
                                    val challenged = title.contains("moment", true) ||
                                        title.contains("Attention", true) ||
                                        body.contains("Verify you are human", true) ||
                                        body.contains("Checking your browser", true)
                                    MotLog.log("WV", "probe#$probes title=$title kids=$kids")
                                    when {
                                        finished.get() -> {}
                                        challenged && probes < 14 -> handler.postDelayed({ step() }, 2500)
                                        kids < 3 && probes < 14 -> handler.postDelayed({ step() }, 2000)
                                        else -> view.evaluateJavascript(
                                            "document.documentElement.outerHTML"
                                        ) { out ->
                                            val html = out?.trim()?.removeSurrounding("\"")
                                                ?.replace("\\\"", "\"")?.replace("\\n", "\n")
                                                ?.replace("\\/", "/")
                                            if (html.isNullOrBlank() || isBlockPage(html)) {
                                                if (probes < 14) handler.postDelayed({ step() }, 2500)
                                                else finish(null)
                                            } else finish(html)
                                        }
                                    }
                                } ?: run { handler.postDelayed({ step() }, 1500) }
                            }
                            handler.postDelayed({ step() }, 1200)
                        }
                        override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean {
                            val u = r?.url?.toString() ?: return false
                            return !u.contains("motphimss", true) && !u.contains("cloudflare", true)
                        }
                    }
                    wv.loadUrl(url, mapOf("Referer" to referer))
                } catch (e: Throwable) {
                    MotLog.log("WV", "err ${e.message}")
                    finish(null)
                }
            }
        }

    /* ============ 3. MAIN PAGE ============ */
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data.format(page)
        val doc = fetchHtml(url)
        if (doc == null) {
            MotLog.log("Main", "KHONG TAI DUOC $url")
            return newHomePageResponse(request.name, emptyList<SearchResponse>(), hasNext = false)
        }
        val items = parseList(doc)
        MotLog.log("Main", "page=$page items=${items.size}")
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty() && page < 60)
    }

    private fun parseList(doc: Document): List<SearchResponse> {
        val candidates = LinkedHashSet<Element>()
        val groupSelectors = listOf(
            ".list-films li.item", ".list-film .item", ".film_list .item",
            ".list-films li", ".movie_list .item", ".flw-item", ".col-item",
            ".film-item", ".movie-item", "article"
        )
        for (s in groupSelectors) doc.select(s).forEach { if (it.selectFirst("a[href]") != null) candidates.add(it) }
        if (candidates.isEmpty()) {
            doc.select("a[href]").forEach { a ->
                val href = a.attr("abs:href")
                if (href.contains("/phim/") || href.contains("/xem-phim/")) candidates.add(a)
            }
        }
        return candidates.mapNotNull { it.toSearchResult() }.distinctBy { it.url }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = fetchHtml("$mainUrl/tim-kiem/?keyword=$encoded") ?: return emptyList()
        return parseList(doc)
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetchHtml(url) ?: return null
        val title = doc.selectFirst("h1, .title, .film-name, .dynamic-name")?.text()?.trim() ?: return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".film-poster img, .poster img, .img-film img")?.absUrl("data-original")
            ?: doc.selectFirst(".film-poster img, .poster img, .img-film img")?.attr("abs:src")
        val description = doc.selectFirst("meta[name=description]")?.attr("content")
            ?: doc.selectFirst(".description, .film-content, .content-info")?.text()?.trim()
        val year = doc.text().let { Regex("""\b(19|20)\d{2}\b""").find(it)?.value?.toIntOrNull() }
        val isTv = url.contains("phim-bo") || doc.select("a[href*=/tap/]").size > 1

        if (isTv) {
            val eps = mutableListOf<Episode>()
            val seen = HashSet<String>()
            doc.select(".server a, .list-episode a, .episode a, .os-list a, .cp-list a, a[href*=/tap/]").forEach { a ->
                val epUrl = a.attr("abs:href")
                if (epUrl.isNotBlank() && seen.add(epUrl) && (epUrl.contains("/tap") || epUrl.contains("/xem-phim"))) {
                    val epName = a.text().trim().ifBlank { "Tập ${eps.size + 1}" }
                    eps.add(newEpisode(epUrl) {
                        this.name = epName
                        this.episode = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull() ?: (eps.size + 1)
                    })
                }
            }
            if (eps.isEmpty()) eps.add(newEpisode(url) { this.name = "Tập 1"; this.episode = 1 })
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                posterUrl = poster; plot = description; this.year = year
            }
        }

        // Phim lẻ: tìm link xem phim thay vì dùng URL trang thông tin
        val watchLink = doc.selectFirst("a[href*=/xem-phim/]")?.attr("abs:href")
            ?: doc.selectFirst(".btn-watch, .btn-play, .play-btn")?.attr("abs:href")
            ?: url.replace("/phim/", "/xem-phim/").let { "$it/tap-01-sv-0/" }

        MotLog.log("Load", "movie watchLink=$watchLink")

        return newMovieLoadResponse(title, url, TvType.Movie, watchLink) {
            posterUrl = poster; plot = description; this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Boolean {
        var emitted = false
        MotLog.log("Links", "data=$data")
        
        val doc = fetchHtml(data) ?: run {
            MotLog.log("Links", "fetchHtml returns null")
            return false
        }
        
        val html = doc.html()
        MotLog.log("Links", "HTML len=${html.length}")
        
        try {
            // 1) Tìm iframe nhúng player
            val iframes = doc.select("iframe[src], iframe[data-src], iframe[data-lazy-src]")
            MotLog.log("Links", "iframes found=${iframes.size}")
            
            iframes.forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { 
                    iframe.attr("abs:data-src").ifBlank { iframe.attr("abs:data-lazy-src") }
                }
                MotLog.log("Links", "iframe src=$src")
                if (src.isNotBlank()) runCatching {
                    if (loadExtractor(src, "$mainUrl/", subtitleCallback, callback)) emitted = true
                }
            }
            
            // 2) Tìm AJAX endpoint để lấy link embed
            val episodeId = Regex("""data-id=["'](\d+)["']""").find(html)?.groupValues?.get(1)
            val episodeSlug = Regex("""/xem-phim/[^/]+/([^/]+)""").find(data)?.groupValues?.get(1)
            
            if (episodeId != null || episodeSlug != null) {
                MotLog.log("Links", "episodeId=$episodeId slug=$episodeSlug")
                
                val ajaxUrls = listOf(
                    "$mainUrl/ajax/episode/list/$episodeId",
                    "$mainUrl/ajax/episode/servers/$episodeId",
                    "$mainUrl/ajax/movie/episodes/$episodeId",
                    "$mainUrl/ajax/video/$episodeId"
                )
                
                for (ajaxUrl in ajaxUrls) {
                    runCatching {
                        val ajaxResp = app.get(ajaxUrl, headers = CloudflareHelper.headersOf(data)).text
                        MotLog.log("Links", "ajax=$ajaxUrl resp=${ajaxResp.take(200)}")
                        
                        val embedLinks = Regex("""["'](https?://[^"']+)["']""").findAll(ajaxResp).map { it.groupValues[1] }
                        embedLinks.forEach { embedUrl ->
                            MotLog.log("Links", "embed from ajax=$embedUrl")
                            runCatching {
                                if (loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)) emitted = true
                            }
                        }
                    }
                }
            }
            
            // 3) Tìm video/source tags trực tiếp
            doc.select("source[src], video[src]").forEach { el ->
                val src = el.attr("abs:src")
                if (src.isNotBlank()) {
                    callback(newExtractorLink(name, name, src,
                        if (src.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                        referer = "$mainUrl/"
                        quality = 1080
                        headers = mapOf("User-Agent" to "Mozilla/5.0", "Referer" to "$mainUrl/")
                    })
                    emitted = true
                }
            }
            
            // 4) Regex tìm m3u8/mp4 trong script
            val m3u8Patterns = listOf(
                """["'](https?://[^"']+\.m3u8[^"']*)["']""",
                """file:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""",
                """src:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""",
                """url:\s*["'](https?://[^"']+\.m3u8[^"']*)["']"""
            )
            
            for (pattern in m3u8Patterns) {
                Regex(pattern).findAll(html).forEach { m ->
                    val url = m.groupValues[1]
                    MotLog.log("Links", "m3u8 regex=$url")
                    callback(newExtractorLink(name, name, url, ExtractorLinkType.M3U8) {
                        referer = "$mainUrl/"
                        quality = 1080
                    })
                    emitted = true
                }
            }
            
            val mp4Patterns = listOf(
                """["'](https?://[^"']+\.mp4[^"']*)["']""",
                """file:\s*["'](https?://[^"']+\.mp4[^"']*)["']"""
            )
            
            for (pattern in mp4Patterns) {
                Regex(pattern).findAll(html).forEach { m ->
                    val url = m.groupValues[1]
                    MotLog.log("Links", "mp4 regex=$url")
                    callback(newExtractorLink(name, name, url, ExtractorLinkType.VIDEO) {
                        referer = "$mainUrl/"
                        quality = 1080
                    })
                    emitted = true
                }
            }
            
            // 5) Tìm link embed trong script tags
            val scriptContent = doc.select("script").joinToString("\n") { it.html() }
            val embedInScript = Regex("""["'](https?://[^"']*(?:embed|player|stream)[^"']*)["']""").findAll(scriptContent)
            embedInScript.forEach { m ->
                val url = m.groupValues[1]
                MotLog.log("Links", "embed in script=$url")
                runCatching {
                    if (loadExtractor(url, "$mainUrl/", subtitleCallback, callback)) emitted = true
                }
            }
            
            // 6) Phụ đề
            doc.select("track[src], .sub-item a, a[href*=.vtt], a[href*=.srt]").forEach { t ->
                val u = t.attr("abs:src").ifBlank { t.attr("abs:href") }
                if (u.isNotBlank()) subtitleCallback(SubtitleFile(t.text().ifBlank { "Vietnamese" }, u))
            }
            
            // 7) SubtitleScraper
            val title = doc.selectFirst("h1, .title, .film-name")?.text()?.trim()
            if (!title.isNullOrBlank()) runCatching {
                SubtitleScraper().fetchSubtitles(title, data.hashCode()).forEach { sub ->
                    subtitleCallback(SubtitleFile(sub.language, sub.fileUrl))
                }
            }.onFailure { MotLog.log("Sub", "${it.message}") }
            
        } catch (e: Throwable) {
            MotLog.log("Links", "${e.javaClass.simpleName}: ${e.message}")
        }
        
        MotLog.log("Links", "emitted=$emitted")
        return emitted
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = if (this.tagName() == "a") this else selectFirst("a[href]") ?: return null
        val href = a.attr("abs:href").trim()
        if (href.isBlank() || href == mainUrl || !(href.contains("/phim/") || href.contains("/xem-phim/"))) return null
        val title = selectFirst(".name, h3, h4, .film-name, .title")?.text()?.trim()
            ?: a.attr("title").trim().ifBlank { a.text().trim() }
        if (title.isNullOrBlank()) return null
        val img = selectFirst("img")
        val poster = img?.absUrl("data-original") ?: img?.absUrl("data-src")
            ?: img?.absUrl("data-lazy-src") ?: img?.attr("abs:src")
        val year = Regex("""\b(19|20)\d{2}\b""").find(text())?.value?.toIntOrNull()
        val isTv = href.contains("phim-bo") || (text()?.contains("Tập", true) == true) || selectFirst(".tick-eps, .episodes") != null
        return if (isTv) newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            posterUrl = poster; this.year = year
        } else newMovieSearchResponse(title, href, TvType.Movie) {
            posterUrl = poster; this.year = year
        }
    }
}
