package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import java.net.URLEncoder

/* ================= AUTO CLIPBOARD ERROR LOGGER ================= */
private object VegaLog {
    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        val fullMsg = if (throwable != null) "[$tag] $msg ➔ ${throwable.message}" else "[$tag] $msg"
        android.util.Log.e("VegaPlugin", fullMsg)
        
        runCatching {
            val ctx = CommonActivity.activity ?: run {
                android.util.Log.w("VegaPlugin", "Context is null, cannot copy to clipboard")
                return@runCatching
            }
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("VegaPlugin_ErrorLog", fullMsg))
            android.util.Log.d("VegaPlugin", "✅ Copied to clipboard: $fullMsg")
        }
    }
}
/* =============================================================== */

class VegaProvider : MainAPI() {
    override var mainUrl = "https://vegamoviee.co.in"
    override var name = "Vega"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true

    // ✅ THÊM USER-AGENT THẬT ĐỂ TRÁNH BỊ CHẶN/TIMEOUT
    private val headers = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Recent Updates",
        "$mainUrl/page/%d/" to "All Movies",
        "$mainUrl/web-series/page/%d/" to "Web Series",
        "$mainUrl/dual-audio/page/%d/" to "Dual Audio"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = if (page == 1 && request.data == "$mainUrl/") {
                mainUrl
            } else {
                val baseUrl = request.data.trimEnd('/')
                "$baseUrl/page/$page/"
            }
            
            // ✅ TĂNG TIMEOUT VÀ DÙNG HEADERS ĐỂ TRÁNH BỊ CHẶN
            val doc = app.get(url, headers = headers, timeout = 30).document
            
            if (doc.text().contains("cloudflare", true) || doc.text().contains("attention required", true)) {
                VegaLog.e("getMainPage", "Blocked by Cloudflare at: $url")
            }
            
            val items = parseList(doc)
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Exception) {
            VegaLog.e("getMainPage", "Failed to load ${request.name} page $page", e)
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun parseList(doc: Document): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        val seenUrls = HashSet<String>()

        doc.select("a").forEach { a ->
            val href = a.attr("abs:href")
            if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
            if (!href.contains(Regex("""/\d+-""")) && !href.endsWith(".html")) return@forEach
            if (href.contains(Regex("""/page/|/category/|/tag/|join-telegram""", RegexOption.IGNORE_CASE))) return@forEach

            // ✅ CẢI TIẾN: Lấy ảnh từ nhiều nguồn (img src, data-src, hoặc background-image trong style)
            val img = a.selectFirst("img")
            val style = a.attr("style")
            
            var poster = ""
            if (img != null) {
                poster = img.absUrl("src").ifBlank { img.absUrl("data-src") }.ifBlank { img.absUrl("data-original") }
            } else if (style.contains("background-image", true)) {
                // Fallback cho trường hợp ảnh nằm trong style="background-image: url('...')"
                val urlMatch = Regex("""url\(['"]?([^'"]+)['"]?\)""").find(style)
                if (urlMatch != null) {
                    poster = urlMatch.groupValues[1]
                    if (!poster.startsWith("http")) poster = "$mainUrl$poster"
                }
            }

            // ✅ LOẠI BỎ ITEM KHÔNG CÓ ẢNH HỢP LỆ ĐỂ TRÁNH LỖI COIL NULL
            if (poster.isBlank() || !poster.startsWith("http")) return@forEach

            val title = a.attr("title").trim().ifBlank { 
                a.selectFirst("h2, h3, h4, .title, .movie-title")?.text()?.trim() ?: a.text().trim() 
            }
            if (title.isBlank() || title.length < 8) return@forEach

            val year = Regex("""\b(19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()
            val isTv = title.contains(Regex("""Season|Episode|S\d{2}|Web Series""", RegexOption.IGNORE_CASE)) || href.contains("web-series")

            if (isTv) {
                items.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                })
            } else {
                items.add(newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                })
            }
            seenUrls.add(href)
        }

        return items.distinctBy { it.url }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val doc = app.get("$mainUrl/?s=$encoded", headers = headers, timeout = 30).document
            parseList(doc)
        } catch (e: Exception) {
            VegaLog.e("search", "Search failed for query: $query", e)
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = app.get(url, headers = headers, timeout = 30).document
            val title = doc.selectFirst("h1, .entry-title, .movie-title")?.text()?.trim() ?: return null
            
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".post-thumbnail img, .movie-poster img, .wp-post-image")?.absUrl("src")
                
            val description = doc.selectFirst("meta[name=description]")?.attr("content")
                ?: doc.selectFirst(".entry-content, .movie-description, .synopsis, .summary")?.text()?.trim()
                
            val year = Regex("""\b(19|20)\d{2}\b""").find(doc.text())?.value?.toIntOrNull()
            
            val isTv = url.contains("web-series", true) || 
                       doc.select("a").count { it.text().contains(Regex("""(E\d+|Episode|Tập|Season|S\d{2})""", RegexOption.IGNORE_CASE)) } > 2

            if (isTv) {
                val eps = mutableListOf<Episode>()
                val seen = HashSet<String>()
                
                doc.select(".entry-content a, .server a, .btn-play").forEach { a ->
                    val epUrl = a.attr("abs:href")
                    val epName = a.text().trim()
                    if (epUrl.isNotBlank() && seen.add(epUrl) && epName.contains(Regex("""\d+p|Download|Server|Episode""", RegexOption.IGNORE_CASE))) {
                        eps.add(newEpisode(epUrl) {
                            this.name = epName.ifBlank { "Episode ${eps.size + 1}" }
                            this.episode = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull() ?: (eps.size + 1)
                        })
                    }
                }
                
                if (eps.isEmpty()) eps.add(newEpisode(url) { this.name = "Episode 1"; this.episode = 1 })
                
                newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                }
            } else {
                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                }
            }
        } catch (e: Exception) {
            VegaLog.e("load", "Failed to load details for: $url", e)
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            var emitted = false
            
            // ✅ TĂNG TIMEOUT CHO TRANG CHI TIẾT ĐỂ TRÁNH LỖI 3003 DO TIMEOUT
            val doc = app.get(data, headers = headers, timeout = 30).document
            val html = doc.html()

            if (html.length < 1000) {
                VegaLog.e("loadLinks", "HTML too short, likely blocked or redirected. Length: ${html.length}")
            }

            // 1. Tìm Iframe trực tiếp
            doc.select("iframe").forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                if (src.isNotBlank() && src.startsWith("http")) {
                    if (loadExtractor(src, mainUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }

            // 2. Quét JavaScript tìm M3U8/MP4
            val jsContent = doc.select("script").joinToString("\n") { it.data() }
            
            Regex("""(https?://[^"'\s]+?\.m3u8[^"'\s]*)""").findAll(jsContent).forEach { match ->
                val url = match.groupValues[1].replace("\\", "")
                callback(newExtractorLink(name, "Direct M3U8", url, ExtractorLinkType.M3U8) {
                    referer = mainUrl
                    quality = 1080
                })
                emitted = true
            }

            // 3. Quét link trong vùng nội dung
            doc.select(".entry-content a, .server a, .btn-play, [data-iframe], [data-link]").forEach { a ->
                val href = a.attr("abs:href").ifBlank { 
                    a.attr("data-iframe").ifBlank { a.attr("data-link") } 
                }
                val text = a.text().trim()
                
                if (href.isNotBlank() && href.startsWith("http") && href != mainUrl) {
                    if (!text.contains("download", true) && !href.contains(Regex("""neodrive|shrinkme|links/""", RegexOption.IGNORE_CASE))) {
                        if (loadExtractor(href, mainUrl, subtitleCallback, callback)) {
                            emitted = true
                        }
                    }
                }
            }

            if (!emitted) {
                VegaLog.e("loadLinks", "No links emitted for: $data", Exception("No embed player or m3u8 found in HTML/JS"))
            }
            
            emitted
        } catch (e: Exception) {
            VegaLog.e("loadLinks", "Critical failure extracting links for: $data", e)
            false
        }
    }
}
