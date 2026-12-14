package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.app
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

class MephimChillProvider(
    private val appContext: Context
) : MainAPI() {

    // ===== Thông tin cơ bản =====
    override var mainUrl = "https://mephimchill.online"
    override var name = "Mê Phim Chill"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val usesWebView = true   // ✅ Bật WebView để vượt Cloudflare khi cần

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

    // ===== Hàm trích xuất phim từ HTML (dùng chung cho mainPage & search) =====
    private fun extractMovies(html: String, label: String): List<SearchResponse> {
        val document = parseHtml(html)

        // Thử nhiều selector để bền vững với các cấu trúc HTML khác nhau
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

                val title = anchor.selectFirst("h1, h2, h3, h4, .title, .name, .movie-title, .text-yellowMain")
                    ?.text()?.trim()
                    ?: anchor.text().trim().takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null

                val poster = anchor.selectFirst("img")?.let { img ->
                    img.attr("data-src").ifBlank { img.attr("src") }.ifBlank { img.attr("data-original") }
                } ?: ""

                newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
                    this.posterUrl = fixUrl(poster)
                }
            }.distinctBy { it.url }

            println("MephimChill: [$label] selector='$selector' → ${items.size} phim")
            if (items.isNotEmpty()) return items
        }

        // Nếu tất cả selector đều rỗng, log thêm các href có sẵn để chẩn đoán
        val allHrefs = document.select("a[href]").map { it.attr("href") }
            .filter { it.contains("phim", ignoreCase = true) }
            .distinct()
            .take(20)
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
            ?: document.selectFirst("meta[property=video:release_date]")?.attr("content")?.take(4)?.toIntOrNull()

        // Danh sách tập
        val episodes = document.select("div.episode a, div.list-episode a, a.episode, div.server a").mapIndexed { i, el ->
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

    // ===== Load link video =====
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val html = safeGet(data)
            val document = parseHtml(html)

            val iframes = document.select("iframe, div.player-embed, div.embed-responsive iframe").mapNotNull {
                it.attr("src").ifBlank { it.attr("data-src") }.ifBlank { null }
            }

            if (iframes.isEmpty()) {
                println("MephimChill: không có iframe trong $data")
                return false
            }

            var found = false
            for (raw in iframes) {
                val embedUrl = fixUrl(raw)
                try {
                    loadExtractor(embedUrl, data, subtitleCallback) { link ->
                        found = true
                        callback(link)
                    }
                } catch (e: Exception) {
                    println("MephimChill: extractor lỗi $embedUrl: ${e.message}")
                }
            }
            found
        } catch (e: Exception) {
            println("MephimChill: loadLinks lỗi: ${e.message}")
            false
        }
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
