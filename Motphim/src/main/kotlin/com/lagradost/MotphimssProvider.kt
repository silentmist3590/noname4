package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.network.CloudflareKiller
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MotphimssProvider : MainAPI() {
    override var mainUrl = "https://motphimss.com"
    override var name = "Motphimss"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "vi"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "$mainUrl/danh-sach/phim-moi-cap-nhat/trang-%d/" to "Phim mới cập nhật",
        "$mainUrl/danh-sach/phim-le/trang-%d/" to "Phim lẻ",
        "$mainUrl/danh-sach/phim-bo/trang-%d/" to "Phim bộ",
        "$mainUrl/the-loai/hanh-dong/trang-%d/" to "Hành động",
        "$mainUrl/the-loai/kinh-dien/trang-%d/" to "Kinh điển"
    )

    // 1. Thêm CloudflareKiller để tự động vượt qua lớp bảo vệ Cloudflare
    private val cloudflareKiller = CloudflareKiller()
    
    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "$mainUrl/"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data.format(page)
        
        // 2. Sử dụng interceptor = cloudflareKiller để xử lý challenge
        val response = app.get(
            url = url,
            headers = defaultHeaders,
            interceptor = cloudflareKiller
        )
        
        val document = response.document

        // 3. Mở rộng CSS Selector để khớp với cấu trúc thực tế của giao diện Motphim/Motchill
        val items = document.select(".flw-item, .item, .film-item, .movie-item, .col-item, article")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        return newHomePageResponse(
            HomePageList(request.name, items),
            hasNext = items.isNotEmpty() // Tự động load thêm trang khi cuộn xuống cuối
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/tim-kiem/?keyword=$encoded"
        
        val document = app.get(
            url = url,
            headers = defaultHeaders,
            interceptor = cloudflareKiller
        ).document

        return document.select(".flw-item, .item, .film-item, .movie-item, .col-item, article")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(
            url = url,
            headers = defaultHeaders,
            interceptor = cloudflareKiller
        ).document

        val title = document.selectFirst("h1, .title, .film-title, .dynamic-name")?.text()?.trim()
            ?: return null
            
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst(".film-poster img, .poster img")?.attr("abs:data-src")
            ?: document.selectFirst(".film-poster img, .poster img")?.attr("abs:src")

        val description = document.selectFirst("meta[name=description]")?.attr("content")
            ?: document.selectFirst(".description, .film-content, .content")?.text()?.trim()

        val year = document.selectFirst(".year, .film-year, .fdi-item")?.text()?.take(4)?.toIntOrNull()

        val isTv = url.contains("/phim-bo/") || document.selectFirst(".list-episode, .episode, .os-list") != null

        if (isTv) {
            val episodes = mutableListOf<Episode>()
            document.select(".os-list a, .list-episode a, .episode a, .server a, .nav-item a").forEach { a ->
                val epUrl = a.attr("abs:href")
                if (epUrl.isNotBlank()) {
                    val epName = a.text().trim().ifBlank { "Tập ${episodes.size + 1}" }
                    val epNum = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull()
                    episodes.add(newEpisode(epUrl) {
                        this.name = epName
                        this.episode = epNum
                    })
                }
            }
            
            // Fallback nếu không tìm thấy danh sách tập riêng lẻ
            if (episodes.isEmpty()) {
                episodes.add(newEpisode(url) {
                    this.name = "Tập 1"
                    this.episode = 1
                })
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var emitted = false
        try {
            val document = app.get(
                url = data,
                headers = defaultHeaders,
                interceptor = cloudflareKiller
            ).document

            // 1) Ưu tiên bắt iframe nhúng trước
            document.select("iframe[src], iframe[data-src]").forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                if (src.isNotBlank()) {
                    try {
                        if (loadExtractor(src, "$mainUrl/", subtitleCallback, callback)) emitted = true
                    } catch (_: Throwable) {}
                }
            }

            // 2) Bắt source / video tag trực tiếp
            document.select("source[src], video[src]").forEach { el ->
                val src = el.attr("abs:src")
                if (src.isNotBlank()) {
                    val isM3u8 = src.contains(".m3u8", true)
                    callback(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = src,
                            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = 1080
                        }
                    )
                    emitted = true
                }
            }

            // 3) Quét link m3u8/mp4 ẩn trong script (Đã sửa lỗi Regex bị hỏng ở bản cũ)
            val m3u8Regex = Regex("""['"](https?://[^"']+\.m3u8[^"']*)['"]""")
            m3u8Regex.findAll(document.html()).forEach { match ->
                val src = match.groupValues[1]
                callback(
                    newExtractorLink(source = name, name = name, url = src, type = ExtractorLinkType.M3U8) {
                        this.referer = "$mainUrl/"
                        this.quality = 1080
                    }
                )
                emitted = true
            }
            
            val mp4Regex = Regex("""['"](https?://[^"']+\.mp4[^"']*)['"]""")
            mp4Regex.findAll(document.html()).forEach { match ->
                val src = match.groupValues[1]
                callback(
                    newExtractorLink(source = name, name = name, url = src, type = ExtractorLinkType.VIDEO) {
                        this.referer = "$mainUrl/"
                        this.quality = 1080
                    }
                )
                emitted = true
            }

            // 4) Gọi SubtitleScraper nếu file này tồn tại trong project của bạn
            try {
                val title = document.selectFirst("h1, .title, .dynamic-name")?.text()?.trim()
                if (!title.isNullOrBlank()) {
                    // Bỏ comment dòng dưới nếu bạn đã có class SubtitleScraper.kt trong project
                    // SubtitleScraper().fetchSubtitles(title, data.hashCode()).forEach { sub ->
                    //     subtitleCallback(SubtitleFile(sub.language, sub.fileUrl))
                    // }
                }
            } catch (_: Throwable) {}

        } catch (e: Throwable) {
            e.printStackTrace()
        }
        return emitted
    }

    // Hàm hỗ trợ chuyển đổi Element HTML thành SearchResponse
    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst("a")?.attr("abs:href")?.trim().orEmpty()
        if (href.isBlank() || href == "#" || href == mainUrl) return null

        val title = selectFirst("h2, h3, .film-name, .film-title, .title")?.text()?.trim()
            ?: selectFirst("a")?.attr("title")?.trim()
            ?: return null

        val poster = selectFirst("img")?.attr("abs:data-src")
            ?: selectFirst("img")?.attr("abs:src")

        val year = selectFirst(".year, .film-year, .fdi-item")?.text()?.take(4)?.toIntOrNull()
        
        val isTv = href.contains("/phim-bo/") || selectFirst(".tick-eps, .episode, .status")?.text()?.contains("Tập", true) == true

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }
}
