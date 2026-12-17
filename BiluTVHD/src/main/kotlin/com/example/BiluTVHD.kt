package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.SubtitleFile
import okhttp3.Headers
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

    // ── Headers & Cloudflare bypass ──────────────────────────────────────────
    private val cfKiller = CloudflareKiller()

    private val baseHeaders = mapOf(
        "User-Agent"      to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                             "AppleWebKit/537.36 (KHTML, like Gecko) " +
                             "Chrome/124.0.0.0 Safari/537.36",
        "Referer"         to "$mainUrl/",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Accept"          to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    )

    // ── Main page categories (hỗ trợ infinite scroll / pagination) ───────────
    override val mainPage = mainPageOf(
        "$mainUrl/phim-le/page/" to "Phim Lẻ",
        "$mainUrl/phim-bo/page/"  to "Phim Bộ",
        "$mainUrl/phim-chieu-rap/page/" to "Phim Chiếu Rạp",
        "$mainUrl/hoat-hinh/page/"      to "Hoạt Hình",
        "$mainUrl/phim-han-quoc/page/"  to "Phim Hàn Quốc",
        "$mainUrl/phim-trung-quoc/page/" to "Phim Trung Quốc",
        "$mainUrl/phim-my/page/"        to "Phim Mỹ",
        "$mainUrl/phim-viet-nam/page/"  to "Phim Việt Nam"
    )

    // ── Utility: safe request with CF bypass + retry ─────────────────────────
    private suspend fun safeGet(url: String): Document? {
        return try {
            val res = app.get(
                url,
                headers   = baseHeaders,
                interceptor = cfKiller,
                timeout   = 30
            )
            Jsoup.parse(res.text)
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    // ── Error clipboard helper ────────────────────────────────────────────────
    private fun logError(e: Exception) {
        // CloudStream tự ghi log; đoạn này đảm bảo stack trace đầy đủ
        val msg = "BiluTVHD ERROR: ${e.javaClass.simpleName}: ${e.message}\n" +
                  e.stackTraceToString()
        android.util.Log.e("BiluTVHD", msg)
        // Copy to clipboard (chỉ hoạt động trên UI thread - best-effort)
        try {
            val ctx = AcraApplication.context
            val cm  = ctx?.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                      as? android.content.ClipboardManager
            cm?.setPrimaryClip(
                android.content.ClipData.newPlainText("BiluTVHD Log", msg)
            )
        } catch (_: Exception) {}
    }

    // ── Main page loader (tự động load thêm khi scroll đến cuối) ─────────────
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

    // ── Search ────────────────────────────────────────────────────────────────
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

    // ── Load detail page ──────────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        val doc = safeGet(url) ?: return null

        val title   = doc.selectFirst("h1.entry-title, h1.film-title, .film-info h1")
                        ?.text()?.trim() ?: return null
        val poster  = doc.selectFirst("div.film-poster img, .entry-thumbnail img")
                        ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        val desc    = doc.selectFirst("div.film-content p, div.entry-content p")
                        ?.text()?.trim()
        val year    = doc.selectFirst(".year, [itemprop=datePublished]")
                        ?.text()?.trim()?.toIntOrNull()
        val tags    = doc.select(".film-info a[rel=tag], .entry-tags a")
                        .map { it.text().trim() }
        val rating  = doc.selectFirst("[itemprop=ratingValue]")
                        ?.attr("content")?.toDoubleOrNull()

        // Phát hiện phim bộ / phim lẻ qua danh sách tập
        val episodeLinks = doc.select("div#list-eps a, .list-episode a, ul.episodelist a")

        return if (episodeLinks.isEmpty()) {
            // ── Phim lẻ ──────────────────────────────────────────────────────
            val dataUrl = doc.selectFirst("div#player, [data-src], iframe[src]")
                            ?.let {
                                it.attr("data-src").ifBlank { it.attr("src") }
                            } ?: url

            newMovieLoadResponse(title, url, TvType.Movie, dataUrl) {
                this.posterUrl  = poster
                this.plot       = desc
                this.year       = year
                this.tags       = tags
                this.rating     = rating?.let { Rating(it.toFloat(), "IMDb") }
            }
        } else {
            // ── Phim bộ ──────────────────────────────────────────────────────
            val episodes = episodeLinks.map { a ->
                Episode(
                    data  = a.attr("href"),
                    name  = a.text().trim(),
                    episode = a.text().replace(Regex("[^0-9]"), "").toIntOrNull()
                )
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot      = desc
                this.year      = year
                this.tags      = tags
                this.rating    = rating?.let { Rating(it.toFloat(), "IMDb") }
            }
        }
    }

    // ── Load links (video servers + chất lượng + phụ đề) ─────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = safeGet(data) ?: return false

        // 1. Thu thập tất cả server từ tab server / button server
        val serverButtons = doc.select(
            "div.server-list a, " +
            "ul.list-server a, " +
            "div#player-tabs .tab-item, " +
            "button[data-server], " +
            "a[data-server]"
        )

        val serversProcessed = mutableSetOf<String>()

        // Helper: load 1 server và extract link
        suspend fun processServerUrl(serverUrl: String, serverName: String) {
            if (serverUrl.isBlank() || serversProcessed.contains(serverUrl)) return
            serversProcessed.add(serverUrl)

            try {
                // Nếu là iframe embed
                if (serverUrl.contains("http")) {
                    loadExtractor(serverUrl, data, subtitleCallback, callback)
                } else {
                    // Có thể là relative path hoặc JS-rendered
                    val embedDoc = safeGet("$mainUrl$serverUrl") ?: return
                    val iframes  = embedDoc.select("iframe[src], [data-src]")
                    iframes.forEach { frame ->
                        val src = frame.attr("src").ifBlank { frame.attr("data-src") }
                        if (src.isNotBlank())
                            loadExtractor(src, data, subtitleCallback, callback)
                    }
                }
            } catch (e: Exception) {
                logError(e)
            }
        }

        if (serverButtons.isEmpty()) {
            // Fallback: tìm iframe trực tiếp trong trang
            doc.select("iframe[src], [data-src]").forEach { el ->
                val src = el.attr("src").ifBlank { el.attr("data-src") }
                processServerUrl(src, "Server")
            }

            // Tìm link m3u8 / mp4 inline
            val body = doc.html()
            Regex("(https?://[^\"' ]+\\.m3u8[^\"' ]*)").findAll(body).forEach { m ->
                callback(
                    ExtractorLink(
                        name()      = "BiluTVHD Direct",
                        name        = "BiluTVHD Direct",
                        url         = m.value,
                        referer     = data,
                        quality     = Qualities.P1080.value,
                        isM3u8      = true,
                        headers     = mapOf("Referer" to data)
                    )
                )
            }
            Regex("(https?://[^\"' ]+\\.mp4[^\"' ]*)").findAll(body).forEach { m ->
                callback(
                    ExtractorLink(
                        source      = "BiluTVHD Direct",
                        name        = "BiluTVHD MP4",
                        url         = m.value,
                        referer     = data,
                        quality     = Qualities.P720.value,
                        isM3u8      = false,
                        headers     = mapOf("Referer" to data)
                    )
                )
            }
        } else {
            serverButtons.forEach { btn ->
                val serverUrl  = btn.attr("data-src")
                                   .ifBlank { btn.attr("href") }
                                   .ifBlank { btn.attr("data-server") }
                val serverName = btn.text().trim().ifBlank { "Server" }
                processServerUrl(serverUrl, serverName)
            }
        }

        // 2. Phụ đề từ trang web gốc
        doc.select("track[src], [data-sub]").forEach { track ->
            val subUrl  = track.attr("src").ifBlank { track.attr("data-sub") }
            val subLang = track.attr("srclang").ifBlank { "vi" }
            val subLabel= track.attr("label").ifBlank {
                if (subLang == "vi") "Tiếng Việt" else "English"
            }
            if (subUrl.isNotBlank())
                subtitleCallback(SubtitleFile(subLabel, subUrl))
        }

        // 3. Load thêm phụ đề từ Wyzie Sub / OpenSub / SUBDL
        val movieTitle = doc.selectFirst("h1")?.text()?.trim() ?: ""
        val imdbId     = extractImdbId(doc)
        loadExternalSubtitles(movieTitle, imdbId, subtitleCallback)

        return true
    }

    // ── Helper: trích IMDB ID từ trang ───────────────────────────────────────
    private fun extractImdbId(doc: Document): String? {
        return doc.select("a[href*=imdb.com/title]").firstOrNull()
            ?.attr("href")
            ?.let { Regex("tt\\d+").find(it)?.value }
    }

    // ── Phụ đề ngoài: Wyzie, OpenSub, SUBDL ─────────────────────────────────
    private suspend fun loadExternalSubtitles(
        title: String,
        imdbId: String?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        var viCount = 0
        var enCount = 0

        // ── Wyzie Sub ────────────────────────────────────────────────────────
        try {
            val wyzieUrl = if (imdbId != null)
                "https://sub.wyzie.ru/search?id=$imdbId&language=vi"
            else
                "https://sub.wyzie.ru/search?query=${title.encode()}&language=vi"

            val wyzieRes = app.get(
                wyzieUrl,
                headers = mapOf("User-Agent" to baseHeaders["User-Agent"]!!)
            )
            val wyzieJson = parseJson<List<WyzieSub>>(wyzieRes.text)
            wyzieJson.take(2).forEach { sub ->
                subtitleCallback(SubtitleFile("Vietsub [Wyzie]", sub.url))
                viCount++
            }
        } catch (e: Exception) { logError(e) }

        // ── SUBDL ────────────────────────────────────────────────────────────
        if (viCount < 2) {
            try {
                val subdlLang = "VI"
                val subdlQuery = if (imdbId != null) imdbId else title.encode()
                val subdlRes = app.get(
                    "https://api.subdl.com/api/v1/subtitles?api_key=YOUR_SUBDL_KEY" +
                    "&film_name=$subdlQuery&languages=$subdlLang",
                    headers = mapOf("User-Agent" to baseHeaders["User-Agent"]!!)
                )
                val subdlJson = parseJson<SubdlResponse>(subdlRes.text)
                subdlJson.subtitles?.take(2 - viCount)?.forEach { sub ->
                    val dlUrl = "https://dl.subdl.com${sub.url}"
                    subtitleCallback(SubtitleFile("Vietsub [SUBDL]", dlUrl))
                    viCount++
                }
            } catch (e: Exception) { logError(e) }
        }

        // ── OpenSubtitles (nếu vẫn chưa đủ 2 vietsub, thêm EN) ──────────────
        if (viCount < 2) {
            try {
                val osLang = if (viCount == 0) "vi" else "en"
                val osRes  = app.get(
                    "https://rest.opensubtitles.org/search/" +
                    (if (imdbId != null) "imdbid-${imdbId.removePrefix("tt")}" else "query-${title.encode()}") +
                    "/sublanguageid-$osLang",
                    headers = mapOf(
                        "User-Agent" to "TemporaryUserAgent",
                        "X-User-Agent" to "temporaryuseragent"
                    )
                )
                val osJson = parseJson<List<OpenSubEntry>>(osRes.text)
                osJson.take(2).forEach { entry ->
                    val label = if (osLang == "vi") "Vietsub [OpenSub]" else "English [OpenSub]"
                    subtitleCallback(SubtitleFile(label, entry.SubDownloadLink))
                    if (osLang == "vi") viCount++ else enCount++
                }
            } catch (e: Exception) { logError(e) }
        }
    }

    // ── String helper ─────────────────────────────────────────────────────────
    private fun String.encode() = java.net.URLEncoder.encode(this, "UTF-8")

    // ── Data classes cho subtitle API ─────────────────────────────────────────
    data class WyzieSub(val url: String, val language: String)
    data class SubdlResponse(val subtitles: List<SubdlEntry>?)
    data class SubdlEntry(val url: String, val language: String)
    data class OpenSubEntry(val SubDownloadLink: String, val LanguageName: String)
}
