package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MotphimssProvider : MainAPI() {

    override var mainUrl = "https://motphimss.com"
    override var name = "Motphimss"

    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    override var lang = "vi"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "$mainUrl/danh-sach/phim-moi-cap-nhat/trang-%d/" to "Phim mới cập nhật",
        "$mainUrl/danh-sach/phim-le/trang-%d/" to "Phim lẻ",
        "$mainUrl/danh-sach/phim-bo/trang-%d/" to "Phim bộ",
        "$mainUrl/the-loai/hanh-dong/trang-%d/" to "Hành động",
        "$mainUrl/the-loai/kinh-dien/trang-%d/" to "Kinh điển"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = request.data.format(page)
        val document = app.get(
            url = url,
            headers = CloudflareHelper.headersOf(mainUrl)
        ).document

        val items = document.select("article, .item, .film-item, .movie-item, .col-item")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        return newHomePageResponse(
            HomePageList(request.name, items),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/tim-kiem/?keyword=$encoded"
        val document = app.get(
            url = url,
            headers = CloudflareHelper.headersOf(mainUrl)
        ).document

        return document.select("article, .item, .film-item, .movie-item, .col-item")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(
            url = url,
            headers = CloudflareHelper.headersOf(mainUrl)
        ).document

        val title = document.selectFirst("h1, .title, .film-title")?.text()?.trim()
            ?: return null

        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst(".poster img, .film-poster img")?.attr("abs:src")

        val description = document.selectFirst("meta[name=description]")?.attr("content")
            ?: document.selectFirst(".description, .film-content")?.text()

        val year = document.selectFirst(".year, .film-year")?.text()?.take(4)?.toIntOrNull()

        val isTv = url.contains("/phim-bo/") || document.selectFirst(".list-episode, .episode") != null

        if (isTv) {
            val episodes = mutableListOf<Episode>()
            document.select(".list-episode a, .episode a, .server a").forEach { a ->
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
                headers = CloudflareHelper.headersOf(mainUrl)
            ).document

            // 1) iframe nhúng
            document.select("iframe[src], iframe[data-src]").forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                if (src.isNotBlank()) {
                    try {
                        if (loadExtractor(src, subtitleCallback, callback)) emitted = true
                    } catch (_: Throwable) {}
                }
            }

            // 2) source / video trực tiếp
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

            // 3) m3u8 trong script
            val m3u8Regex = Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""")
            m3u8Regex.findAll(document.html()).forEach { match ->
                val src = match.groupValues[1]
                callback(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = src,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = 1080
                    }
                )
                emitted = true
            }

            // 4) phụ đề
            try {
                val title = document.selectFirst("h1, .title")?.text()?.trim()
                if (!title.isNullOrBlank()) {
                    SubtitleScraper().fetchSubtitles(title, data.hashCode()).forEach { sub ->
                        subtitleCallback(SubtitleFile(sub.language, sub.fileUrl))
                    }
                }
            } catch (_: Throwable) {}

        } catch (_: Throwable) {}

        return emitted
    }

    // ============================================================
    // Chuyển Element HTML thành SearchResponse
    // ============================================================
    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst("a")?.attr("abs:href")?.trim().orEmpty()
        if (href.isBlank()) return null

        val title = selectFirst("h2, h3, .title, .film-title")?.text()?.trim()
            ?: selectFirst("a")?.attr("title")?.trim()
            ?: return null

        val poster = selectFirst("img")?.attr("abs:src")
            ?: selectFirst("img")?.attr("abs:data-src")

        val year = selectFirst(".year, .film-year")?.text()?.take(4)?.toIntOrNull()

        val isTv = href.contains("/phim-bo/") || selectFirst(".episode, .status")?.text()?.contains("Tập", true) == true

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
