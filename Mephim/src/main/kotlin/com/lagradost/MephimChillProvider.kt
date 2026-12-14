package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.app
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

    // ===== Request an toàn, tự động vượt Cloudflare =====
    private suspend fun safeGet(url: String, extraHeaders: Map<String, String> = emptyMap()): String {
        val headers = defaultHeaders + extraHeaders

        // Lớp 1: app.get thường
        val first = runCatching { app.get(url, headers = headers) }.getOrNull()
        if (first != null && first.code !in 400..499 &&
            !first.text.contains("Just a moment", ignoreCase = true) &&
            first.text.length > 1000
        ) {
            println("MephimChill: lớp 1 OK (${first.text.length} chars)")
            return first.text
        }
        println("MephimChill: lớp 1 thất bại, code=${first?.code}, length=${first?.text?.length}")

        // Lớp 2: CloudflareKiller
        val second = runCatching {
            app.get(url, headers = headers, interceptor = CloudflareKiller()).text
        }.getOrNull()
        if (second != null && second.length > 1000 &&
            !second.contains("Just a moment", ignoreCase = true)
        ) {
            println("MephimChill: lớp 2 (CloudflareKiller) OK (${second.length} chars)")
            return second
        }
        println("MephimChill: lớp 2 thất bại, length=${second?.length}")

        // Lớp 3: trả về nội dung ngắn nhất có được để tránh crash
        return second ?: first?.text ?: ""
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

    // ===== Trích xuất poster đúng (bỏ ảnh play button, giải mã proxy Next.js) =====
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

        // Ưu tiên data-src (lazy load), sau đó data-original, cuối cùng src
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
        val url = "${request.data}?page=$page"
        println("MephimChill: getMainPage → $url")

        val html = safeGet(url)
        println("MephimChill: getMainPage HTML length=${html.length}")

        if (html.length < 1000) {
            println("MephimChill: HTML quá ngắn, nội dung: ${html.take(300)}")
            return newHomePageResponse(request.name, emptyList())
        }

        val items = extractMovies(html, request.name)
        return newHomePageResponse(request.name, items)
    }

    // ===== Tìm kiếm =====
    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/tim-kiem?name=$encoded"
        val html = safeGet(url)
        return extractMovies(html, "search:$query")
    }

    // ===== Load chi tiết phim =====
    override suspend fun load(url: String): LoadResponse? {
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

        return if (episodes.isNotEmpty()) {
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
    }

    // ===== Load link video (đi qua nút "Xem phim") =====
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            // Bước 1: Tải trang chi tiết phim
            val detailHtml = safeGet(data)
            val detailDoc = parseHtml(detailHtml)

            // Bước 2: Tìm nút "Xem phim" hoặc link dẫn đến trang xem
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
                        println("MephimChill: tìm thấy nút xem với selector='$selector' → $watchUrl")
                        break
                    }
                }
            }

            // Nếu không tìm thấy nút "Xem phim", thử tìm iframe có sẵn trong trang chi tiết
            if (watchUrl == null) {
                println("MephimChill: không tìm thấy nút Xem phim, thử iframe trong trang chi tiết")
                val iframes = detailDoc.select(
                    "iframe, div.player-embed iframe, div.embed-responsive iframe"
                ).mapNotNull { it.attr("src").ifBlank { it.attr("data-src") }.ifBlank { null } }
                if (iframes.isNotEmpty()) {
                    return extractFromIframes(iframes, data, subtitleCallback, callback)
                }
                println("MephimChill: không có iframe trong trang chi tiết")
                return false
            }

            // Bước 3: Tải trang xem phim
            println("MephimChill: tải trang xem → $watchUrl")
            val watchHtml = safeGet(watchUrl)
            val watchDoc = parseHtml(watchHtml)
            println("MephimChill: trang xem HTML length=${watchHtml.length}")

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

            if (iframes.isEmpty()) {
                // Fallback: tìm link m3u8/mp4 trực tiếp trong HTML/script
                val directLinks = findDirectVideoLinks(watchHtml)
                if (directLinks.isNotEmpty()) {
                    return extractDirectLinks(directLinks, watchUrl, subtitleCallback, callback)
                }
                println("MephimChill: không có iframe hoặc link trực tiếp trong trang xem")
                return false
            }

            // Bước 5: Trích xuất video từ các iframe
            return extractFromIframes(iframes, watchUrl, subtitleCallback, callback)

        } catch (e: Exception) {
            println("MephimChill: loadLinks lỗi: ${e.message}")
            false
        }
    }

    // ===== Trích xuất từ danh sách iframe =====
    private suspend fun extractFromIframes(
        iframes: List<String>,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        for (raw in iframes) {
            val embedUrl = fixUrl(raw)
            try {
                loadExtractor(embedUrl, referer, subtitleCallback) { link ->
                    found = true
                    callback(link)
                }
            } catch (e: Exception) {
                println("MephimChill: extractor lỗi cho $embedUrl: ${e.message}")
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

    // ===== Trích xuất từ link trực tiếp =====
    private suspend fun extractDirectLinks(
        links: List<String>,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        for (link in links) {
            try {
                when {
                    link.contains(".m3u8") -> {
                        callback(
                            newExtractorLink(
                                source = name,
                                name = name,
                                url = link,
                                type = ExtractorLinkType.M3U8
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
                    link.contains(".mp4") -> {
                        callback(
                            newExtractorLink(
                                source = name,
                                name = name,
                                url = link,
                                type = ExtractorLinkType.MP4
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
                }
            } catch (e: Exception) {
                println("MephimChill: lỗi tạo link trực tiếp $link: ${e.message}")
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
