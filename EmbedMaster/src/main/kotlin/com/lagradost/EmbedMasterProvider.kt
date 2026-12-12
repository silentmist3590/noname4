package com.lagradost

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSearchResponse
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        private const val UA_SEARCH = "Mozilla/5.0 (Linux; Android 7.0; SM-T500) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108.0.0.0 Safari/537.36"
        private const val SITE_HOST = "https://embedmaster.link"
    }

    override val mainPage = listOf(
        MainPageRequest("Phim mới", "$SITE_HOST/movies", false),
        MainPageRequest("Phim bộ mới", "$SITE_HOST/tv-shows", false)
    )

    private suspend fun searchOnSite(query: String, page: Int = 1): List<com.lagradost.cloudstream3.SearchResponse> =
        withContext(Dispatchers.IO) {
            try {
                // EmbedMaster có endpoint tìm kiếm. Nếu không dùng được endpoint này,
                // thay bằng URL search thực tế của trang mà bạn muốn scrape.
                val searchUrl = "$SITE_HOST/search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page"
                val doc = Jsoup.connect(searchUrl)
                    .userAgent(UA_SEARCH)
                    .timeout(15000)
                    .get()
                parseCards(doc)
            } catch (_: Exception) {
                emptyList()
            }
        }

    private fun parseCards(doc: org.jsoup.nodes.Document): List<com.lagradost.cloudstream3.SearchResponse> {
        val result = mutableListOf<com.lagradost.cloudstream3.SearchResponse>()
        // Thử các selector phổ biến cho card phim
        val cards = doc.select(".movie-card, .poster-card, .item, .video-card, .card, .movie-item")
            .ifEmpty { doc.select("a[href*='/movie/'], a[href*='/tv/']") }

        val seen = mutableSetOf<String>()
        for (el in cards) {
            val link = el.selectFirst("a[href]") ?: continue
            val href = link.attr("abs:href").ifBlank { link.attr("href") }
            if (!href.contains("/movie/") && !href.contains("/tv/")) continue
            if (!seen.add(href)) continue

            val title = el.selectFirst(".title, .movie-title, .name, .card-title, h2, h3")
                ?.text()?.trim()?.ifBlank { link.text().trim() } ?: link.text().trim()
            if (title.isBlank()) continue

            val poster: String? = el.selectFirst("img")?.let {
                it.attr("abs:src").ifBlank { it.attr("data-src").ifBlank { it.attr("src") } }
            }?.takeIf { it.isNotBlank() && !it.startsWith("data:") }

            val isTv = href.contains("/tv/")
            val resp = if (isTv) {
                newTvSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = poster
                }
            }
            result.add(resp)
        }
        return result
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return withContext(Dispatchers.IO) {
            try {
                val url = when (page) {
                    1 -> request.data
                    else -> "${request.data}?page=$page"
                }
                val doc = Jsoup.connect(url).userAgent(UA_SEARCH).timeout(15000).get()
                val items = parseCards(doc)
                val hasNext = items.isNotEmpty()
                newHomePageResponse(listOf(HomePageList(request.name, items)), hasNext)
            } catch (_: Exception) {
                newHomePageResponse(emptyList(), false)
            }
        }
    }

    override suspend fun search(query: String): List<com.lagradost.cloudstream3.SearchResponse>? {
        return searchOnSite(query, 1)
    }

    override suspend fun load(url: String): LoadResponse? {
        // Trích xuất ID từ URL
        val id = when {
            url.startsWith("embedmaster:movie:") -> url.removePrefix("embedmaster:movie:")
            url.contains("/movie/") -> url.substringAfterLast("/movie/").substringBefore("?").substringBefore("/")
            url.contains("/tv/") -> url.substringAfterLast("/tv/").substringBefore("?").substringBefore("/")
            else -> url
        }.takeWhile { it.isLetterOrDigit() || it == '-' }.ifBlank { "unknown" }

        val isTv = url.contains("/tv/") || url.startsWith("embedmaster:tv:")

        return withContext(Dispatchers.IO) {
            try {
                val detailUrl = if (isTv) "$SITE_HOST/tv/$id" else "$SITE_HOST/movie/$id"
                val doc = Jsoup.connect(detailUrl).userAgent(UA_SEARCH).timeout(15000).get()
                val title = doc.selectFirst("h1, .title, .movie-title")?.text()?.trim()
                    ?: "EmbedMaster"
                val poster = doc.selectFirst("img.poster, .poster img, meta[property=og:image]")?.let {
                    it.attr("content").ifBlank { it.attr("abs:src").ifBlank { it.attr("src") } }
                }?.takeIf { it.isNotBlank() }
                val year = doc.selectFirst(".year, .release-year")?.text()?.take(4)?.toIntOrNull()
                val plot = doc.selectFirst(".plot, .overview, .description, meta[name=description]")?.let {
                    it.attr("content").ifBlank { it.text() }
                }?.takeIf { it.isNotBlank() }

                if (isTv) {
                    newTvSeriesLoadResponse(title, url, TvType.TvSeries, "embedmaster:tv:$id:1:1") {
                        this.posterUrl = poster
                        this.year = year
                        this.plot = plot
                    }
                } else {
                    newMovieLoadResponse(title, url, TvType.Movie, "embedmaster:movie:$id") {
                        this.posterUrl = poster
                        this.year = year
                        this.plot = plot
                    }
                }
            } catch (_: Exception) {
                // Fallback: vẫn trả về LoadResponse để loadLinks có thể chạy
                if (isTv) {
                    newTvSeriesLoadResponse("EmbedMaster", url, TvType.TvSeries, "embedmaster:tv:$id:1:1")
                } else {
                    newMovieLoadResponse("EmbedMaster", url, TvType.Movie, "embedmaster:movie:$id")
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return EmbedMasterExtractor().invoke(data, subtitleCallback, callback)
    }
}
