package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.requestCreator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class MephimChillProvider(
    private val appContext: Context
) : MainAPI() {

    // ===== Thông tin cơ bản =====
    override var mainUrl = "https://mephimchill.online"
    override var name = "Mê Phim Chill"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val usesWebView = true

    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama
    )

    // ===== Header giả lập trình duyệt =====
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "vi-VN,vi;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        )

    // ===== Hàm copy clipboard để debug =====
    private fun copyToClipboard(label: String, text: String) {
        try {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText(label, text)
            clipboard.setPrimaryClip(clip)
            println("MephimChill: đã copy '$label' vào clipboard (${text.length} chars)")
        } catch (e: Exception) {
            println("MephimChill: copyToClipboard lỗi: ${e.message}")
        }
    }

    // ===== Request an toàn: timeout + vượt Cloudflare =====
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
                println("MephimChill: lớp 1 OK (${first.text.length} chars) → $url")
                return@withTimeoutOrNull first.text
            }
            println("MephimChill: lớp 1 thất bại code=${first?.code}, len=${first?.text?.length} → $url")

            val second = runCatching {
                app.get(url, headers = headers, interceptor = CloudflareKiller()).text
            }.getOrNull()
            if (second != null && second.length > 1000 &&
                !second.contains("Just a moment", ignoreCase = true)
            ) {
                println("MephimChill: lớp 2 (CFKiller) OK (${second.length} chars) → $url")
                return@withTimeoutOrNull second
            }
            println("MephimChill: lớp 2 thất bại len=${second?.length} → $url")

            second ?: first?.text ?: ""
        } ?: "".also { println("MephimChill: safeGet TIMEOUT cho $url") }
    }

    private fun parseHtml(html: String): Document = Jsoup.parse(html, mainUrl)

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
            } catch (_: Exception) { }
        }

        return fixUrl(rawUrl)
    }

    private fun extractMovies(html: String, label: String): List<SearchResponse> {
        val document = parseHtml(html)

        val selectorCandidates = listOf(
            "a[href^=/phim/]",
            "a[href*=/phim/]",
            "div.movie-item a",
            "article.movie-item a",
            "div.item-movie a"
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

            println("MephimChill: [$label] selector='$selector' → ${items.size} phim")
            if (items.isNotEmpty()) return items
        }

        return emptyList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = "${request.data}?page=$page"
            println("MephimChill: getMainPage → $url")
            val html = safeGet(url)
            println("MephimChill: getMainPage HTML length=${html.length}")

            if (html.length < 1000) {
                return newHomePageResponse(request.name, emptyList())
            }

            val items = extractMovies(html, request.name)
            newHomePageResponse(request.name, items)
        } catch (e: CancellationException) {
            newHomePageResponse(request.name, emptyList())
        } catch (e: Exception) {
            println("MephimChill: getMainPage lỗi: ${e.message}")
            newHomePageResponse(request.name, emptyList())
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "$mainUrl/tim-kiem?name=$encoded"
            val html = safeGet(url)
            extractMovies(html, "search:$query")
        } catch (e: CancellationException) {
            emptyList()
        } catch (e: Exception) {
            println("MephimChill: search lỗi: ${e.message}")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val html = safeGet(url)
            val document = parseHtml(html)

            val title = document.selectFirst("h1")?.text()?.trim() ?: return null

            val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.selectFirst("img.poster, div.poster img")?.let {
                    it.attr("data-src").ifBlank { it.attr("src") }
                }

            val description = document.selectFirst("meta[name=description]")?.attr("content")
                ?: document.selectFirst("div.description, div.content, div.plot")?.text()?.trim()

            val year = document.selectFirst("span.year, a.year")?.text()?.toIntOrNull()
                ?: document.selectFirst("meta[property=video:release_date]")
                    ?.attr("content")?.take(4)?.toIntOrNull()

            val episodes = document.select(
                "div.episode a, div.list-episode a, a.episode, div.server a"
            ).mapIndexed { i, el ->
                val epUrl = fixUrl(el.attr("href"))
                val epName = el.text().trim().ifBlank { "Tập ${i + 1}" }
                newEpisode(epUrl) {
                    this.name = epName
                    this.episode = i + 1
                }
            }

            if (episodes.isNotEmpty()) {
                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster?.let { fixUrl(it) }
                    this.plot = description
                    this.year = year
                }
            } else {
                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster?.let { fixUrl(it) }
                    this.plot = description
                    this.year = year
                }
            }
        } catch (e: CancellationException) {
            null
        } catch (e: Exception) {
            println("MephimChill: load lỗi: ${e.message}")
            null
        }
    }

    // ===== Load link video (đã bổ sung clipboard log và cải thiện tìm watchUrl) =====
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debugLog = StringBuilder()
        fun log(msg: String) {
            println("MephimChill: $msg")
            debugLog.appendLine(msg)
        }

        try {
            log("=== loadLinks BẮT ĐẦU ===")
            log("data = $data")

            // Bước 1: Tải trang chi tiết
            val detailHtml = safeGet(data, referer = mainUrl)
            val detailDoc = parseHtml(detailHtml)
            log("trang chi tiết HTML len = ${detailHtml.length}")

            // Ghi lại tất cả các href có chứa "tap" hoặc "maychu" để debug
            val specialHrefs = detailDoc.select("a[href]").map { it.attr("href") }
                .filter { it.contains("tap=", true) || it.contains("maychu=", true) }
            log("Các href chứa tap/maychu: $specialHrefs")

            // Bước 2: Tìm nút "Xem phim"
            val watchSelectors = listOf(
                "a:contains(Xem phim)",
                "a:contains(Xem)",
                "a[href*=/xem-phim/]",
                "a[href*=/watch/]",
                "a[href*=tap=]",
                "a[href*=maychu=]",
                "a.watch-btn",
                "a.btn-watch",
                "button:contains(Xem phim)",
                "div.watch-button a",
                "div.buttons a"
            )

            var watchUrl: String? = null
            for (selector in watchSelectors) {
                val element = detailDoc.selectFirst(selector)
                if (element != null) {
                    val href = element.attr("href").ifBlank { element.attr("data-href") }
                    log("selector '$selector' → href='$href'")
                    if (href.isNotBlank()) {
                        watchUrl = fixUrl(href)
                        log("→ watchUrl = $watchUrl")
                        break
                    }
                }
            }

            // Fallback: nếu không tìm thấy nút, thử xây dựng URL từ data + query parameters
            if (watchUrl == null) {
                log("Không tìm thấy nút Xem phim. Thử fallback xây dựng URL từ data.")
                // Thử thêm ?tap=FULL&maychu=vietsub (dựa trên thông tin người dùng)
                val fallbackUrl = if (data.contains("?")) {
                    "$data&tap=FULL&maychu=vietsub"
                } else {
                    "$data?tap=FULL&maychu=vietsub"
                }
                log("Fallback URL thử nghiệm: $fallbackUrl")
                // Tạm thời dùng fallback này để kiểm tra
                watchUrl = fallbackUrl
            }

            // Bước 3: Tải trang xem
            log("tải trang xem → $watchUrl")
            val watchHtml = safeGet(watchUrl, referer = data)
            val watchDoc = parseHtml(watchHtml)
            log("trang xem HTML len = ${watchHtml.length}")

            if (watchHtml.length < 500) {
                log("trang xem quá ngắn, có thể bị chặn hoặc URL sai")
                copyToClipboard("MephimChill Debug", debugLog.toString())
                return false
            }

            // Bước 4: Tìm iframe
            val iframes = watchDoc.select(
                "iframe, div.player-embed iframe, div.embed-responsive iframe, div#player iframe"
            ).mapNotNull { el ->
                val src = el.attr("src").ifBlank { el.attr("data-src") }.ifBlank { el.attr("data-embed") }
                src.ifBlank { null }
            }

            log("tìm thấy ${iframes.size} iframe trong trang xem")
            iframes.forEachIndexed { i, url -> log("iframe[$i] = $url") }

            val referers = listOf(watchUrl, data, mainUrl)

            if (iframes.isEmpty()) {
                val directLinks = findDirectVideoLinks(watchHtml)
                log("không có iframe, tìm thấy ${directLinks.size} link trực tiếp")
                if (directLinks.isNotEmpty()) {
                    directLinks.forEachIndexed { i, l -> log("direct[$i] = $l") }
                    val result = extractDirectLinks(directLinks, watchUrl, subtitleCallback, callback)
                    copyToClipboard("MephimChill Debug", debugLog.toString())
                    return result
                }
                log("không có iframe hoặc link trực tiếp")
                copyToClipboard("MephimChill Debug", debugLog.toString())
                return false
            }

            // Bước 5: Trích xuất từ iframe
            val result = extractFromIframesWithLog(iframes, referers, subtitleCallback, callback, ::log)
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return result

        } catch (e: CancellationException) {
            log("loadLinks bị hủy")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false
        } catch (e: Exception) {
            log("loadLinks lỗi: ${e.message}")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false
        }
    }

    // ===== Trích xuất từ iframe (có log) =====
    private suspend fun extractFromIframesWithLog(
        iframes: List<String>,
        referers: List<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        log: (String) -> Unit
    ): Boolean {
        var found = false

        for (raw in iframes) {
            val embedUrl = fixUrl(raw)
            var extracted = false
            log("xử lý iframe → $embedUrl")

            // Cách 1: loadExtractor với nhiều referer
            for (ref in referers) {
                if (extracted) break
                try {
                    log("thử loadExtractor ref=$ref")
                    loadExtractor(embedUrl, ref, subtitleCallback) { link ->
                        found = true
                        extracted = true
                        callback(link)
                        log("loadExtractor THÀNH CÔNG: ${link.url}")
                    }
                } catch (e: Exception) {
                    log("loadExtractor lỗi (ref=$ref): ${e.message}")
                }
            }

            // Cách 2: tải iframe và tìm link tĩnh
            if (!extracted) {
                log("loadExtractor thất bại, thử tải iframe trực tiếp")
                try {
                    val iframeHtml = safeGet(embedUrl, referer = referers.first())
                    val directLinks = findDirectVideoLinks(iframeHtml)
                    log("tìm thấy ${directLinks.size} link trong iframe")
                    if (directLinks.isNotEmpty()) {
                        directLinks.forEachIndexed { i, l -> log("iframeDirect[$i] = $l") }
                        extractDirectLinks(directLinks, referers.first(), subtitleCallback, callback)
                        found = true
                        extracted = true
                    }
                } catch (e: Exception) {
                    log("tải iframe lỗi: ${e.message}")
                }
            }

            // Cách 3: WebViewResolver
            if (!extracted) {
                log("thử WebViewResolver cho $embedUrl")
                try {
                    val resolver = WebViewResolver(Regex("""\.m3u8|\.mp4"""))
                    val sniffedRequest = resolver.resolveUsingWebView(
                        requestCreator(
                            "GET", embedUrl,
                            headers = mapOf("User-Agent" to userAgent),
                            referer = referers.first()
                        )
                    ).first

                    val videoUrl = sniffedRequest?.url?.toString()
                    log("WebView sniff được: $videoUrl")

                    if (!videoUrl.isNullOrBlank()) {
                        val isM3u8 = videoUrl.contains(".m3u8")
                        callback(
                            newExtractorLink(
                                source = name,
                                name = name,
                                url = videoUrl,
                                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                this.referer = referers.first()
                                this.headers = mapOf(
                                    "Referer" to referers.first(),
                                    "User-Agent" to userAgent
                                )
                            }
                        )
                        found = true
                        extracted = true
                    }
                } catch (e: Exception) {
                    log("WebViewResolver lỗi: ${e.message}")
                }
            }

            if (!extracted) {
                log("KHÔNG trích xuất được link từ $embedUrl")
            }
        }

        return found
    }

    private fun findDirectVideoLinks(html: String): List<String> {
        val links = mutableListOf<String>()
        Regex("""(https?://[^\s"'<>]+\.m3u8[^\s"'<>]*)""").findAll(html).forEach {
            links.add(it.groupValues[1])
        }
        Regex("""(https?://[^\s"'<>]+\.mp4[^\s"'<>]*)""").findAll(html).forEach {
            links.add(it.groupValues[1])
        }
        return links.distinct()
    }

    private suspend fun extractDirectLinks(
        links: List<String>,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        for (link in links) {
            try {
                var extractedThis = false
                loadExtractor(link, referer, subtitleCallback) { l ->
                    found = true
                    extractedThis = true
                    callback(l)
                }
                if (!extractedThis) {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = link,
                            type = if (link.contains(".m3u8")) {
                                ExtractorLinkType.M3U8
                            } else {
                                ExtractorLinkType.VIDEO
                            }
                        ) {
                            this.referer = referer
                            this.headers = mapOf(
                                "Referer" to referer,
                                "User-Agent" to userAgent
                            )
                        }
                    )
                    found = true
                }
            } catch (e: Exception) {
                println("MephimChill: lỗi extract $link: ${e.message}")
            }
        }
        return found
    }

    private fun fixUrl(url: String): String {
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
    }
}
