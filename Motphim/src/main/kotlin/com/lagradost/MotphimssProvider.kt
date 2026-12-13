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

    // ============================================================
    // TRANG CHỦ
    // ============================================================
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

    // ============================================================
    // TÌM KIẾM
    // ============================================================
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

    // ============================================================
    // TRANG CHI TIẾT PHIM
    // ============================================================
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

        val isTv = url.contains("/phim-bo/") || document.selectFirst(".episode, .list-episode") != null

        val episodes = mutableListOf<Episode>()

        if (isTv) {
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
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
        }.takeIf { isTv } ?: newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
        }
    }

    // ============================================================
    // LOAD VIDEO
    // ============================================================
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

            // 2) thẻ source / video trực tiếp
            document.select("source[src], video[src]").forEach { el ->
                val src = el.attr("abs:src")
                if (src.isNotBlank()) {
                    val type = if (src.contains(".mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                    callback(
                        ExtractorLink(
                            this.name,
                            this.name,
                            src,
                            "$mainUrl/",
                            type,
                            quality = getQualityFromName(el.attr("title"))
                        )
                    )
                    emitted = true
                }
            }

            // 3) m3u8 trong script
            val m3u8Regex = Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""")
            m3u8Regex.findAll(document.html()).forEach { match ->
                val src = match.groupValues[1]
                callback(
                    ExtractorLink(
                        this.name,
                        this.name,
                        src,
                        "$mainUrl/",
                        ExtractorLinkType.M3U8,
                        quality = Qualities.Unknown.value
                    )
                )
                emitted = true
            }

            // Phụ đề
            try {
                val title = document.selectFirst("h1, .title")?.text()?.trim()
                if (!title.isNullOrBlank()) {
                    SubtitleScraper().fetchSubtitles(title, data.hashCode()).forEach { sub ->
                        subtitleCallback(SubtitleFile(sub.language, sub.fileUrl))
                    }
                }
            } catch (_: Throwable) {}

        } catch (e: Throwable) {
            CloudflareHelper.logAndCopy("MotphimssProvider", "loadLinks error: ${e.message}")
        }

        return emitted
    }

    // ============================================================
    // HÀM PHỤ
    // ============================================================
    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst("a")?.attr("abs:href") ?: return null
        if (href.isBlank()) return null

        val title = selectFirst("h2, h3, .title")?.text()?.trim()
            ?: selectFirst("a")?.attr("title")
            ?: return null
        if (title.isBlank()) return null

        val poster = selectFirst("img")?.attr("abs:src")
            ?: selectFirst("img")?.attr("abs:data-src")

        return newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = poster
        }
    }
}
