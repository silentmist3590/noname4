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
            val ctx = CommonActivity.activity ?: return@runCatching
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("VegaPlugin_ErrorLog", fullMsg))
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
            val doc = app.get(url).document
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

        // Quét các container chứa bài viết
        val containers = doc.select("article, .post, .movie-item, .flw-item, .item, .recent-movie, .col-item, .box, .post-item")
        val elementsToScan = if (containers.isNotEmpty()) containers else doc.select("h2 a, h3 a, h4 a, .title a, .movie-title a")

        elementsToScan.forEach { element ->
            val a = if (element.tagName() == "a") element else element.selectFirst("a[href]") ?: return@forEach
            val href = a.attr("abs:href")
            
            if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
            if (!href.contains(Regex("""/\d+-""")) && !href.endsWith(".html")) return@forEach

            val img = element.selectFirst("img") ?: a.selectFirst("img")
            if (img == null) return@forEach

            val title = a.attr("title").trim().ifBlank { 
                element.selectFirst("h2, h3, h4, .title, .movie-title")?.text()?.trim() ?: a.text().trim() 
            }
            if (title.isBlank() || title.length < 5) return@forEach

            val poster = img.absUrl("src").ifBlank { img.absUrl("data-src") }.ifBlank { img.absUrl("data-original") }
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
            val doc = app.get("$mainUrl/?s=$encoded").document
            parseList(doc)
        } catch (e: Exception) {
            VegaLog.e("search", "Search failed for query: $query", e)
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = app.get(url).document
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
                
                // Đối với phim bộ, cố gắng tìm các tập trong nội dung bài viết
                doc.select(".entry-content a").forEach { a ->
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
            val doc = app.get(data).document
            val html = doc.html()

            // ==========================================
            // CHIẾN LƯỢC 1: Tìm trực tiếp Iframe (Embed Player)
            // ==========================================
            doc.select("iframe").forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                if (src.isNotBlank() && src.startsWith("http")) {
                    if (loadExtractor(src, mainUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }

            // ==========================================
            // CHIẾN LƯỢC 2: Quét JavaScript để tìm link M3U8/MP4 trực tiếp
            // (Nhiều trang nhúng biến JS chứa link player như hetka452fer.com)
            // ==========================================
            val scripts = doc.select("script")
            val jsContent = scripts.joinToString("\n") { it.data() }

            // Regex tìm link m3u8
            Regex("""(https?://[^"'\s]+?\.m3u8[^"'\s]*)""").findAll(jsContent).forEach { match ->
                val url = match.groupValues[1].replace("\\", "")
                callback(newExtractorLink(name, "Direct M3U8", url, ExtractorLinkType.M3U8) {
                    referer = mainUrl
                    quality = 1080
                })
                emitted = true
            }

            // Regex tìm link mp4/mkv
            Regex("""(https?://[^"'\s]+?\.(?:mp4|mkv)[^"'\s]*)""").findAll(jsContent).forEach { match ->
                val url = match.groupValues[1].replace("\\", "")
                callback(newExtractorLink(name, "Direct Video", url, ExtractorLinkType.VIDEO) {
                    referer = mainUrl
                    quality = 1080
                })
                emitted = true
            }

            // Regex tìm các biến khởi tạo player phổ biến (file: "...", source: "...")
            Regex("""(?:file|source|src)\s*:\s*["'](https?://[^"']+)["']""").findAll(jsContent).forEach { match ->
                val url = match.groupValues[1]
                if (url.contains(Regex("""\.(m3u8|mp4|mkv)""", RegexOption.IGNORE_CASE))) {
                    callback(newExtractorLink(name, "Player Source", url, ExtractorLinkType.VIDEO) {
                        referer = mainUrl
                        quality = 1080
                    })
                    emitted = true
                } else {
                    // Nếu là link player trung gian, đưa vào loadExtractor
                    if (loadExtractor(url, mainUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }

            // ==========================================
            // CHIẾN LƯỢC 3: Xử lý các nút "Server" có chứa data-attribute
            // ==========================================
            doc.select(".server a, .btn-play, [data-iframe], [data-link], [data-server]").forEach { a ->
                val dataSrc = a.attr("data-iframe").ifBlank { 
                    a.attr("data-link").ifBlank { a.attr("data-server") } 
                }
                if (dataSrc.isNotBlank() && dataSrc.startsWith("http")) {
                    if (loadExtractor(dataSrc, mainUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }

            // ==========================================
            // CHIẾN LƯỢC 4: Fallback - Thử loadExtractor cho các link không phải download
            // ==========================================
            if (!emitted) {
                doc.select("a").forEach { a ->
                    val text = a.text().trim()
                    val href = a.attr("abs:href")
                    // Bỏ qua các link rõ ràng là trang tổng hợp download
                    if (href.isNotBlank() && !text.contains("download", true) && !href.contains("neodrive", true) && !href.contains("shrinkme", true)) {
                        if (loadExtractor(href, mainUrl, subtitleCallback, callback)) {
                            emitted = true
                        }
                    }
                }
            }

            if (!emitted) {
                VegaLog.e("loadLinks", "No links emitted for: $data", Exception("No embed player or m3u8 found"))
            }
            
            emitted
        } catch (e: Exception) {
            VegaLog.e("loadLinks", "Critical failure extracting links for: $data", e)
            false
        }
    }
}
