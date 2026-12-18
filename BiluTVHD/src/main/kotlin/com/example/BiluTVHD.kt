package com.example // Đổi lại package của bạn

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

    override val mainPage = mainPageOf(
        "$mainUrl/phim-le"          to "Phim Lẻ",
        "$mainUrl/phim-bo"          to "Phim Bộ",
        "$mainUrl/hoat-hinh"        to "Hoạt Hình",
        "$mainUrl/the-loai/hanh-dong" to "Phim Hành Động",
        "$mainUrl/quoc-gia/han-quoc"  to "Phim Hàn Quốc",
        "$mainUrl/quoc-gia/trung-quoc" to "Phim Trung Quốc",
        "$mainUrl/quoc-gia/my"        to "Phim Mỹ",
        "$mainUrl/quoc-gia/viet-nam"  to "Phim Việt Nam"
    )

    private fun logError(e: Throwable) {
        val msg = "BiluTVHD ERROR: ${e.javaClass.simpleName}: ${e.message}\n" + e.stackTraceToString()
        android.util.Log.e("BiluTVHD", msg)
        try {
            val ctx = CloudStreamApp.context
            val cm  = ctx?.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("BiluTVHD Log", msg))
        } catch (_: Exception) {}
    }

    private fun logMessage(msg: String) {
        android.util.Log.e("BiluTVHD", msg)
        try {
            val ctx = CloudStreamApp.context
            val cm  = ctx?.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("BiluTVHD Log", msg))
        } catch (_: Exception) {}
    }

    private suspend fun safeGet(url: String): Document? {
        return try {
            val res = app.get(url, headers = baseHeaders, interceptor = cfKiller, timeout = 30)
            Jsoup.parse(res.text)
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val baseUrl = if (request.data.endsWith("/")) request.data else "${request.data}/"
        val url = if (page == 1) baseUrl else "${baseUrl}page/$page/"
        val doc = safeGet(url) ?: return null

        val items = doc.select("article.tile, main article").mapNotNull { el ->
            val a     = el.selectFirst("a") ?: return@mapNotNull null
            val href  = a.attr("href")
            val title = el.selectFirst("strong, .title")?.text()?.trim() ?: a.attr("title").trim()
            val thumb = el.selectFirst("img")?.let { it.attr("src").ifBlank { it.attr("data-src") } } ?: ""

            if (href.isBlank() || title.isBlank()) return@mapNotNull null

            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = thumb
            }
        }

        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${query.replace(" ", "+")}"
        val doc = safeGet(url) ?: return emptyList()

        return doc.select("article.tile, main article").mapNotNull { el ->
            val a     = el.selectFirst("a") ?: return@mapNotNull null
            val href  = a.attr("href")
            val title = el.selectFirst("strong, .title")?.text()?.trim() ?: a.attr("title").trim()
            val thumb = el.selectFirst("img")?.let { it.attr("src").ifBlank { it.attr("data-src") } } ?: ""

            if (href.isBlank() || title.isBlank()) return@mapNotNull null

            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = thumb
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = safeGet(url) ?: return null

        val title  = doc.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = doc.selectFirst("div.fd-poster img, .entry-thumbnail img, article.fd-movie img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        val desc   = doc.selectFirst(".fd-synopsis, div.film-content p")?.text()?.trim()
        val year   = doc.selectFirst(".fd-facts dt:contains(Năm) + dd, .year")?.text()?.trim()?.toIntOrNull()

        val articleTag = doc.selectFirst("article.fd-movie")
        val dataFilmAttr = articleTag?.attr("data-film") ?: ""
        
        val realEpisodes = doc.select("section.fd-episodes .fd-numbers a.fd-number, div#list-eps a")
        val isMovie = dataFilmAttr.contains("\"type\":\"single\"") || realEpisodes.isEmpty()

        return if (isMovie) {
            val playerScreen = doc.selectFirst("#fd-screen")
            val dataSrc = playerScreen?.attr("data-src") ?: url

            newMovieLoadResponse(title, url, TvType.Movie, dataSrc) {
                this.posterUrl = poster
                this.plot      = desc
                this.year      = year
            }
        } else {
            val episodes = realEpisodes.mapNotNull { a ->
                val epUrl = a.attr("href").ifBlank { return@mapNotNull null }
                val epName = a.selectFirst("b")?.text()?.trim() ?: a.text().trim().ifBlank { "Tập" }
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
        val targetUrl = if (data.contains("/player/?v=")) {
            data
        } else {
            val doc = safeGet(data) ?: run {
                logMessage("BiluTVHD Error: safeGet returned null for data=$data")
                return false
            }
            doc.selectFirst("#fd-screen")?.attr("data-src") ?: data
        }

        if (targetUrl.isBlank()) {
            logMessage("BiluTVHD Error: targetUrl is blank")
            return false
        }

        try {
            val res = app.get(targetUrl, headers = baseHeaders, interceptor = cfKiller)
            val finalUrl = res.url

            val uri = android.net.Uri.parse(finalUrl)
            var m3u8Url = uri.getQueryParameter("url") ?: ""

            if (m3u8Url.isBlank()) {
                val regex = Regex("""https?://[^\s"'<>]+?\.m3u8[^\s"'<>]*""")
                m3u8Url = regex.find(res.text)?.value ?: ""
            }

            if (m3u8Url.isBlank()) {
                logMessage("BiluTVHD Error: m3u8Url not found. targetUrl=$targetUrl, finalUrl=$finalUrl, response=${res.text.take(300)}")
                return false
            }

            callback(
                newExtractorLink(
                    source = this.name,
                    name   = "BiluTVHD",
                    url    = m3u8Url,
                    type   = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://player.phimapi.com/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf(
                        "Referer" to "https://player.phimapi.com/",
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                    )
                }
            )
            return true
        } catch (e: Exception) {
            logError(e)
        }

        return false
    }
}
