package com.lagradost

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

    // ===== Request an toàn: timeout + vượt Cloudflare =====
    private suspend fun safeGet(
        url: String,
        referer: String = "$mainUrl/",
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val headers = defaultHeaders + extraHeaders + mapOf("Referer" to referer)

        return withTimeoutOrNull(15_000L) {
            // Lớp 1: app.get thường
            val first = runCatching { app.get(url, headers = headers) }.getOrNull()
            if (first != null && first.code !in 400..499 &&
                !first.text.contains("Just a moment", ignoreCase = true) &&
                first.text.length > 1000
            ) {
                println("MephimChill: lớp 1 OK (${first.text.length} chars) → $url")
                return@withTimeoutOrNull first.text
            }
            println("MephimChill: lớp 1 thất bại code=${first?.code}, len=${first?.text?.length} → $url")

            // Lớp 2: CloudflareKiller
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

    // ===== Parse HTML =====
    private fun parseHtml(html: String): Document = Jsoup.parse(html, mainUrl)

    // ===== 5 hàng phim theo yêu cầu =====
    override val mainPage = mainPageOf(
        "$mainUrl/the-loai/hanh-dong" to "Hành Động",
        "$mainUrl/the-loai/phim-hai" to "Hài",
        "$mainUrl/the-loai/co-trang" to "Cổ Trang",
        "$mainUrl/the-loai/chien-tranh" to "Chiến Tranh",
        "$mainUrl/the-loai/phim-18" to "Phim 18+"
    )

    // ===== Trích xuất poster đúng =====
    private fun extractPosterUrl(anchor: Element): String {
        val imgs = anchor.select("img")
        if (imgs.isEmpty()) return ""

        // Bỏ qua ảnh có alt/class/src chứa "icon" hoặc "play"
        val posterImg = imgs.firstOrNull { img ->
            val alt = img.attr("alt").lowercase()
            val cls = img.className().lowercase()
            val src = img.attr("src").lowercase()
            !alt.contains("icon") && !alt.contains("play") &&
                    !cls.contains("play") && !src.contains("play-button")
        } ?: return ""

        // Ưu tiên data-src, sau đó data-original, cuối cùng src
        val rawUrl = posterImg.attr("data-src").ifBlank {
            posterImg.attr("data-original").ifBlank { posterImg.attr("src") }
        }
        if (rawUrl.isBlank()) return ""

        // Giải mã proxy Next.js: /_next/image?url=...&w=...&q=75
        if (rawUrl.contains("/_next/image") && rawUrl.contains("url=")) {
            val encoded = rawUrl.substringAfter("url=").substringBefore("&")
            try {
                val decoded = URLDecoder.decode(encoded, "UTF-8")
                if (decoded.startsWith("http")) return decoded
            } catch (_: Exception) { }
        }

        return fixUrl(rawUrl)
    }

    // ===== Trích xuất phim từ HTML (dùng chung cho mainPage & search) =====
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

        val allHrefs = document.select("a[href]").map { it.attr("href") }
            .filter { it.contains("phim", ignoreCase = true) }
            .distinct().take(20)
        println("MephimChill: [$label] không tìm thấy phim. Mẫu href: $allHrefs")
        return emptyList()
    }

    // ===== Lấy danh sách phim cho trang chính =====
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = "${request.data}?page=$page"
            println("MephimChill: getMainPage → $url")

            val html = safeGet(url)
            println("MephimChill: getMainPage HTML length=${html.length}")

            if (html.length < 1000) {
                println("MephimChill: HTML quá ngắn, nội dung: ${html.take(300)}")
                return newHomePageResponse(request.name, emptyList())
            }

            val items = extractMovies(html, request.name)
            newHomePageResponse(request.name, items)
        } catch (e: CancellationException) {
            println("MephimChill: getMainPage bị hủy (CancellationException)")
            newHomePageResponse(request.name, emptyList())
        } catch (e: Exception) {
            println("MephimChill: getMainPage lỗi: ${e.message}")
            newHomePageResponse(request.name, emptyList())
        }
    }

    // ===== Tìm kiếm =====
    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "$mainUrl/tim-kiem?name=$encoded"
            val html = safeGet(url)
            extractMovies(html, "search:$query")
        } catch (e: CancellationException) {
            println("MephimChill: search bị hủy")
            emptyList()
        } catch (e: Exception) {
            println("MephimChill: search lỗi: ${e.message}")
            emptyList()
        }
    }

    // ===== Load chi tiết phim =====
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

            // Danh sách tập (nếu là phim bộ)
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
            println("MephimChill: load bị hủy")
            null
        } catch (e: Exception) {
            println("MephimChill: load lỗi: ${e.message}")
            null
        }
    }

    // ===== Load link video =====
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            println("MephimChill: loadLinks bắt đầu với data=$data")

            // Bước 1: Tải trang chi tiết phim
            val detailHtml = safeGet(data, referer = mainUrl)
            val detailDoc = parseHtml(detailHtml)
            println("MephimChill: trang chi tiết HTML len=${detailHtml.length}")

            // Bước 2: Tìm nút "Xem phim"
            val watchSelectors = listOf(
                "a:contains(Xem phim)",
                "a:contains(Xem)",
                "a[href*=/xem-phim/]",
                "a[href*=/watch/]",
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
                    if (href.isNotBlank()) {
                        watchUrl = fixUrl(href)
                        println("MephimChill: nút xem selector='$selector' → $watchUrl")
                        break
                    }
                }
            }

            // Fallback: iframe có sẵn trong trang chi tiết
            if (watchUrl == null) {
                println("MephimChill: không có nút Xem phim, thử iframe trong trang chi tiết")
                val iframes = detailDoc.select(
                    "iframe, div.player-embed iframe, div.embed-responsive iframe"
                ).mapNotNull {
                    it.attr("src").ifBlank { it.attr("data-src") }.ifBlank { null }
                }
                if (iframes.isNotEmpty()) {
                    val referers = listOf(data, mainUrl)
                    return extractFromIframes(iframes, referers, subtitleCallback, callback)
                }
                println("MephimChill: không có iframe trong trang chi tiết")
                return false
            }

            // Bước 3: Tải trang xem phim (referer là trang chi tiết)
            println("MephimChill: tải trang xem → $watchUrl")
            val watchHtml = safeGet(watchUrl, referer = data)
            val watchDoc = parseHtml(watchHtml)
            println("MephimChill: trang xem HTML len=${watchHtml.length}")

            if (watchHtml.length < 500) {
                println("MephimChill: trang xem quá ngắn, có thể bị chặn")
                return false
            }

            // Bước 4: Tìm iframe trong trang xem
            val iframes = watchDoc.select(
                "iframe, div.player-embed iframe, div.embed-responsive iframe, div#player iframe"
            ).mapNotNull { el ->
                val src = el.attr("src").ifBlank { el.attr("data-src") }.ifBlank { el.attr("data-embed") }
                src.ifBlank { null }
            }

            println("MephimChill: tìm thấy ${iframes.size} iframe trong trang xem")

            // Danh sách referer theo thứ tự ưu tiên
            val referers = listOf(watchUrl, data, mainUrl)

            if (iframes.isEmpty()) {
                // Fallback: tìm link m3u8/mp4 trực tiếp trong HTML/script
                val directLinks = findDirectVideoLinks(watchHtml)
                if (directLinks.isNotEmpty()) {
                    println("MephimChill: tìm thấy ${directLinks.size} link trực tiếp")
                    return extractDirectLinks(directLinks, watchUrl, subtitleCallback, callback)
                }
                println("MephimChill: không có iframe hoặc link trực tiếp")
                return false
            }

            // Bước 5: Trích xuất video từ iframe (nhiều referer + fallback)
            return extractFromIframes(iframes, referers, subtitleCallback, callback)

        } catch (e: CancellationException) {
            println("MephimChill: loadLinks bị hủy")
            false
        } catch (e: Exception) {
            println("MephimChill: loadLinks lỗi: ${e.message}")
            false
        }
    }

    // ===== Trích xuất từ iframe: 3 cách fallback =====
    private suspend fun extractFromIframes(
        iframes: List<String>,
        referers: List<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false

        for (raw in iframes) {
            val embedUrl = fixUrl(raw)
            var extracted = false
            println("MephimChill: xử lý iframe → $embedUrl")

            // --- Cách 1: loadExtractor với nhiều referer ---
            for (ref in referers) {
                if (extracted) break
                try {
                    println("MephimChill: thử loadExtractor ref=$ref")
                    loadExtractor(embedUrl, ref, subtitleCallback) { link ->
                        found = true
                        extracted = true
                        callback(link)
                    }
                } catch (e: Exception) {
                    println("MephimChill: loadExtractor lỗi (ref=$ref): ${e.message}")
                }
            }

            // --- Cách 2: tải iframe và tìm link tĩnh ---
            if (!extracted) {
                println("MephimChill: loadExtractor thất bại, thử tải iframe trực tiếp")
                try {
                    val iframeHtml = safeGet(embedUrl, referer = referers.first())
                    val directLinks = findDirectVideoLinks(iframeHtml)
                    if (directLinks.isNotEmpty()) {
                        println("MephimChill: tìm thấy ${directLinks.size} link trong iframe")
                        extractDirectLinks(directLinks, referers.first(), subtitleCallback, callback)
                        found = true
                        extracted = true
                    }
                } catch (e: Exception) {
                    println("MephimChill: tải iframe lỗi: ${e.message}")
                }
            }

            // --- Cách 3: WebViewResolver sniff link động ---
            if (!extracted) {
                println("MephimChill: thử WebViewResolver cho $embedUrl")
                try {
                    val resolver = WebViewResolver(Regex("""\.m3u8|\.mp4"""))
                    val sniffed = resolver.resolveUsingWebView(
                        requestCreator(
                            "GET", embedUrl,
                            headers = mapOf(
                                "Referer" to referers.first(),
                                "User-Agent" to userAgent
                            )
                        )
                    )
                    sniffed?.forEach { url ->
                        println("MephimChill: WebView sniff được: $url")
                        if (url.contains(".m3u8")) {
                            callback(
                                newExtractorLink(
                                    source = name,
                                    name = name,
                                    url = url,
                                    type = ExtractorLinkType.M3U8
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
                        } else if (url.contains(".mp4")) {
                            callback(
                                newExtractorLink(
                                    source = name,
                                    name = name,
                                    url = url,
                                    type = ExtractorLinkType.VIDEO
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
                    }
                } catch (e: Exception) {
                    println("MephimChill: WebViewResolver lỗi: ${e.message}")
                }
            }

            if (!extracted) {
                println("MephimChill: KHÔNG trích xuất được link từ $embedUrl")
            }
        }

        return found
    }

    // ===== Tìm link video trực tiếp trong HTML/script =====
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

    // ===== Trích xuất từ link trực tiếp (dùng loadExtractor — version-agnostic) =====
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
                    // Fallback tạo ExtractorLink thủ công
                    println("MephimChill: loadExtractor không trả link, tạo thủ công cho $link")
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

    // ===== Chuẩn hóa URL =====
    private fun fixUrl(url: String): String {
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
    }
}
