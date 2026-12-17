package com.example // Hãy sửa thành package thực tế của bạn (vd: com.lagradost.cloudstream3.plugins)

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.CloudStreamApp
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class BiluTVHD : MainAPI() {

    override var mainUrl = "https://bilutvhd.net"
    override var name = "BiluTVHD"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama,
        TvType.Anime
    )

    private val cfKiller = CloudflareKiller()

    private val baseHeaders = mapOf(
        "User-Agent"      to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Referer"         to "$mainUrl/",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    // 1. Sửa URL: bỏ /page/ ra khỏi khai báo gốc
    override val mainPage = mainPageOf(
        "$mainUrl/phim-le"         to "Phim Lẻ",
        "$mainUrl/phim-bo"         to "Phim Bộ",
        "$mainUrl/phim-chieu-rap"  to "Phim Chiếu Rạp",
        "$mainUrl/hoat-hinh"       to "Hoạt Hình",
        "$mainUrl/phim-han-quoc"   to "Phim Hàn Quốc",
        "$mainUrl/phim-trung-quoc" to "Phim Trung Quốc",
        "$mainUrl/phim-my"         to "Phim Mỹ",
        "$mainUrl/phim-viet-nam"   to "Phim Việt Nam"
    )

    private suspend fun safeGet(url: String): Document? {
        return try {
            val res = app.get(url, headers = baseHeaders, interceptor = cfKiller, timeout = 30)
            Jsoup.parse(res.text)
        } catch (e: Exception) {
            android.util.Log.e("BiluTVHD", e.stackTraceToString())
            null
        }
    }

    // 2. Sửa getMainPage: Xử lý logic /page/n/ chuẩn xác và Selector mới
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val url = if (page == 1) request.data else "${request.data}/page/$page/"
        val doc = safeGet(url) ?: return null

        // Selector chính xác từ Playwright: main article
        val items = doc.select("main article").mapNotNull { el ->
            val a     = el.selectFirst("a") ?: return@mapNotNull null
            val href  = a.attr("href")
            val title = el.selectFirst("strong")?.text()?.trim() ?: a.attr("title").trim()
            val thumb = el.selectFirst("img")?.attr("src")?.ifBlank { el.selectFirst("img")?.attr("data-src") }
                          ?: ""

            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = thumb
            }
        }

        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${query.replace(" ", "+")}"
        val doc = safeGet(url) ?: return emptyList()

        return doc.select("main article").mapNotNull { el ->
            val a     = el.selectFirst("a") ?: return@mapNotNull null
            val href  = a.attr("href")
            val title = el.selectFirst("strong")?.text()?.trim() ?: a.attr("title").trim()
            val thumb = el.selectFirst("img")?.attr("src")?.ifBlank { el.selectFirst("img")?.attr("data-src") }
                          ?: ""
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = thumb
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = safeGet(url) ?: return null

        val title  = doc.selectFirst("h1.entry-title, h1.film-title, .film-info h1")?.text()?.trim() ?: return null
        val poster = doc.selectFirst("div.film-poster img, .entry-thumbnail img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        val desc   = doc.selectFirst("div.film-content p, div.entry-content p")?.text()?.trim()
        val year   = doc.selectFirst(".year, [itemprop=datePublished]")?.text()?.trim()?.toIntOrNull()

        val episodeLinks = doc.select("div#list-eps a, .list-episode a, ul.episodelist a")

        return if (episodeLinks.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot      = desc
                this.year      = year
            }
        } else {
            val episodes = episodeLinks.mapNotNull { a ->
                val epUrl = a.attr("href").ifBlank { return@mapNotNull null }
                val epName = a.text().trim().ifBlank { "Tập" }
                val epNum  = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull()

                newEpisode(epUrl) {
                    this.name    = epName
                    this.episode = epNum
                }
            }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot      = desc
                this.year      = year
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Logica loadLinks cũ của bạn giữ nguyên, nó đã dùng đúng factory method
        val doc = safeGet(data) ?: return false
        
        doc.select("iframe[src], div#player [data-src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }
            if (src.isNotBlank()) {
                callback(
                    newExtractorLink(
                        source = this.name,
                        name   = "BiluTVHD",
                        url    = src,
                        type   = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = baseHeaders
                    }
                )
            }
        }
        return true
    }
}
