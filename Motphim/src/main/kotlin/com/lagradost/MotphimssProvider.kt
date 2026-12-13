package com.lagradost.motphimss

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Element

class MotphimssProvider : MainAPI() {
    override var mainUrl = "https://motphimss.com"
    override var name = "Motphimss"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    override var lang = "vi"
    override val hasMainPage = true
    override val hasSearch = true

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
            .mapNotNull { element -> element.toSearchResponse() }

        return HomePageResponse(
            listOf(HomePageList(request.name, items)),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()

        val keyword = query.trim().replace(" ", "+")
        val url = "$mainUrl/tim-kiem/?keyword=$keyword"

        val document = app.get(
            url = url,
            headers = CloudflareHelper.headersOf(mainUrl)
        ).document

        return document.select("article, .item, .film-item, .movie-item, .col-item")
            .mapNotNull { element -> element.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = selectFirst("a[href]")?.attr("abs:href")
            ?.takeIf { it.startsWith("http") }
            ?: return null

        val title = selectFirst("h2, h3, h4, .title, .name, a[title]")?.text()
            ?.takeIf { it.isNotBlank() }
            ?: selectFirst("a[title]")?.attr("title")
            ?: return null

        val posterUrl = selectFirst("img")?.attr("abs:src")
            ?: selectFirst("img")?.attr("abs:data-src")

        val year = text()
            .let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }

        val isSeries = href.contains("phim-bo", true) ||
            text().contains("Tập", true) ||
            text().contains("Season", true)

        return newMovieSearchResponse(
            name = title.trim(),
            url = href,
            type = if (isSeries) TvType.TvSeries else TvType.Movie
        ) {
            this.posterUrl = posterUrl
            this.year = year
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(
            url = url,
            headers = CloudflareHelper.headersOf(mainUrl)
        ).document

        val title = document.selectFirst("h1, .title, .film-name")?.text()
            ?.trim()
            ?: url.split("/").last { it.isNotBlank() }

        val posterUrl = document.selectFirst("img.poster, img.film-poster, .poster img, .thumb img")
            ?.attr("abs:src")

        val description = document.selectFirst(".description, .content, .summary, .story")
            ?.text()
            ?.trim()

        val year = document.text()
            .let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }

        val episodes = mutableListOf<Episode>()

        document.select("a[href*='tap-'], .episode a[href], .list-episode a[href]").forEach { element ->
            val epUrl = element.attr("abs:href")
            val epName = element.text().trim().ifBlank { "Tập" }
            if (epUrl.startsWith("http")) {
                episodes.add(newEpisode(epUrl) {
                    name = epName
                })
            }
        }

        val isSeries = episodes.isNotEmpty() || url.contains("phim-bo", true)

        return if (isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = posterUrl
                this.year = year
                this.plot = description
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = posterUrl
                this.year = year
                this.plot = description
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val sources = VideoScraper.extract(data)
        if (sources.isEmpty()) return false

        for (source in sources) {
            callback(
                newExtractorLink(
                    source = name,
                    name = source.name,
                    url = source.url,
                    type = source.type
                ) {
                    this.referer = source.referer.ifBlank { mainUrl }
                    this.quality = source.quality
                    this.headers = source.headers
                }
            )
        }

        SubtitleScraper.load(
            title = data,
            subtitleCallback = subtitleCallback
        )

        return true
    }
}
