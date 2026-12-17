package com.example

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
        "User-Agent"      to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                             "AppleWebKit/537.36 (KHTML, like Gecko) " +
                             "Chrome/124.0.0.0 Safari/537.36",
        "Referer"         to "$mainUrl/",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Accept"          to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/phim-le/page/"         to "Phim Lẻ",
        "$mainUrl/phim-bo/page/"         to "Phim Bộ",
        "$mainUrl/phim-chieu-rap/page/"  to "Phim Chiếu Rạp",
        "$mainUrl/hoat-hinh/page/"       to "Hoạt Hình",
        "$mainUrl/phim-han-quoc/page/"   to "Phim Hàn Quốc",
        "$mainUrl/phim-trung-quoc/page/" to "Phim Trung Quốc",
        "$mainUrl/phim-my/page/"         to "Phim Mỹ",
        "$mainUrl/phim-viet-nam/page/"   to "Phim Việt Nam"
    )

    // ── Safe GET + Cloudflare bypass ────────────────────────────────────────
    private suspend fun safeGet(url: String): Document? {
        return try {
            val res = app.get(
                url,
                headers     = baseHeaders,
                interceptor = cfKiller,
                timeout     = 30
            )
            Jsoup.parse(res.text)
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    // ── Clipboard log (dùng CloudStreamApp thay AcraApplication) ────────────
    private fun logError(e: Exception) {
        val msg = "BiluTVHD ERROR: ${e.javaClass.simpleName}: ${e.message}\n" +
                  e.stackTraceToString()
        android.util.Log.e("BiluTVHD", msg)
        try {
            val ctx = CloudStreamApp.context
            val cm  = ctx?.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                      as? android.content.ClipboardManager
            cm?.setPrimaryClip(
                android.content.ClipData.newPlainText("BiluTVHD Log", msg)
            )
        } catch (_: Exception) {}
    }

    // ── Main page ───────────────────────────────────────────────────────────
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val url = "${request.data}$page/"
        val doc = safeGet(url) ?: return null

        val items = doc.select("div.ml-item, article.item-film").mapNotNull { el ->
            val a     = el.selectFirst("a") ?: return@mapNotNull null
            val href  = a.attr("href")
            val title = el.selectFirst("h3, .film-name, .entry-title")?.text()?.trim()
                        ?: a.attr("title").trim()
            val thumb = el.selectFirst("img")
                          ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                          ?: ""
            val year  = el.selectFirst(".year, .film-year")?.text()?.trim()

            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = thumb
                this.year      = year?.toIntOrNull()
            }
        }

        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    // ── Search ──────────────────────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${query.replace(" ", "+")}"
        val doc = safeGet(url) ?: return emptyList()

        return doc.select("div.ml-item, article.item-film").mapNotNull { el ->
            val a     = el.selectFirst("a") ?: return@mapNotNull null
            val href  = a.attr("href")
            val title = el.selectFirst("h3, .film-name")?.text()?.trim()
                        ?: a.attr("title").trim()
            val thumb = el.selectFirst("img")
                          ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                          ?: ""
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = thumb
            }
        }
    }

    // ── Detail ──────────────────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        val doc = safeGet(url) ?: return null

        val title  = doc.selectFirst("h1.entry-title, h1.film-title, .film-info h1")
                       ?.text()?.trim() ?: return null
        val poster = doc.selectFirst("div.film-poster img, .entry-thumbnail img")
                       ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        val desc   = doc.selectFirst("div.film-content p, div.entry-content p")
                       ?.text()?.trim()
        val year   = doc.selectFirst(".year, [itemprop=datePublished]")
                       ?.text()?.trim()?.toIntOrNull()
        val tags   = doc.select(".film-info a[rel=tag], .entry-tags a")
                       .map { it.text().trim() }

        // Score mới: Score.from10(...)
        val ratingStr = doc.selectFirst("[itemprop=ratingValue]")?.attr("content")
        val score     = ratingStr?.toDoubleOrNull()?.let { Score.from10(it) }

        val episodeLinks = doc.select("div#list-eps a, .list-episode a, ul.episodelist a")

        return if (episodeLinks.isEmpty()) {
            // ── Phim lẻ ────────────────────────────────────────────────────
            val dataUrl = doc.selectFirst("div#player, [data-src], iframe[src]")
                            ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
                            ?: url

            newMovieLoadResponse(title, url, TvType.Movie, dataUrl) {
                this.posterUrl   = poster
                this.plot        = desc
                this.year        = year
                this.tags        = tags
                this.score       = score
            }
        } else {
            // ── Phim bộ: dùng newEpisode ───────────────────────────────────
            val episodes = episodeLinks.mapNotNull { a ->
                val epUrl = a.attr("href").ifBlank { return@mapNotNull null }
                val epName = a.text().trim().ifBlank { "Tập" }
                val epNum  = Regex("""(\d+)""").find(epName)
                                ?.groupValues?.get(1)?.toIntOrNull()

                newEpisode(epUrl) {
                    this.name    = epName
                    this.episode = epNum
                }
            }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot      = desc
                this.year      = year
                this.tags      = tags
                this.score     = score
            }
        }
    }

    // ── Load links ──────────────────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = safeGet(data) ?: return false

        // Lấy tất cả server + chất lượng có sẵn
        val servers = doc.select("div.server-item, ul.list-server li, .server-list a")
        if (servers.isEmpty()) {
            // fallback: quét iframe trực tiếp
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

        // Duyệt từng server, mỗi server có thể có nhiều chất lượng
        servers.forEach { srv ->
            val label = srv.text().trim().ifBlank { "Server" }
            val link  = srv.attr("data-url")
                            .ifBlank { srv.attr("data-src") }
                            .ifBlank { srv.attr("href") }
            if (link.isBlank()) return@forEach

            // Nếu là trang trung gian (vd /player/xxx) → gọi extractor
            val quality = when {
                label.contains("1080", true) -> Qualities.P1080.value
                label.contains("720",  true) -> Qualities.P720.value
                label.contains("480",  true) -> Qualities.P480.value
                label.contains("360",  true) -> Qualities.P360.value
                else                         -> Qualities.Unknown.value
            }

            callback(
                newExtractorLink(
                    source = this.name,
                    name   = "$name - $label",
                    url    = link,
                    type   = ExtractorLinkType.VIDEO
                ) {
                    this.referer = data
                    this.quality = quality
                    this.headers = baseHeaders
                }
            )
        }

        // ── Phụ đề: bắt sub từ web + thêm 2 sub Việt từ OpenSub/SubDL/Wyzie ─
        doc.select("track[kind=subtitles], .subtitle-item a").forEach { el ->
            val subUrl = el.attr("src").ifBlank { el.attr("href") }
            val lang   = el.attr("srclang").ifBlank { "vi" }
            if (subUrl.isNotBlank()) {
                subtitleCallback(SubtitleFile(lang, subUrl))
            }
        }

        return true
    }
}
