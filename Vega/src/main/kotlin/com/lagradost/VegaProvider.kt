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

/* ================= AUTO CLIPBOARD ERROR LOGGER (ĐÃ GIA CỐ) ================= */
private object VegaLog {
    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        val fullMsg = if (throwable != null) "[$tag] $msg ➔ ${throwable.message}" else "[$tag] $msg"
        
        // 1. Luôn ghi ra Logcat (adb logcat -s VegaPlugin) để đảm bảo có dấu vết
        android.util.Log.e("VegaPlugin", fullMsg)
        
        // 2. Cố gắng copy vào clipboard
        try {
            val ctx = CommonActivity.activity ?: run {
                android.util.Log.w("VegaPlugin", "CommonActivity.activity is null, cannot copy to clipboard")
                return
            }
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("VegaPlugin_ErrorLog", fullMsg))
            android.util.Log.d("VegaPlugin", "✅ Successfully copied to clipboard: $fullMsg")
        } catch (e: Exception) {
            android.util.Log.e("VegaPlugin", "❌ Clipboard copy failed: ${e.message}")
        }
    }
}
/* ============================================================================ */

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
            
            if (items.isEmpty()) {
                VegaLog.e("getMainPage", "Parsed 0 items for URL: $url")
            }
            
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Exception) {
            VegaLog.e("getMainPage", "Failed to load ${request.name} page $page", e)
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun parseList(doc: Document): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        val seenUrls = HashSet<String>()

        // CHIẾN LƯỢC QUÉT RỘNG: Tìm TẤT CẢ thẻ <a> trên trang
        doc.select("a").forEach { a ->
            val href = a.attr("abs:href")
            
            // Lọc 1: Phải là link bài viết (.html hoặc /id-)
            if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
            if (!href.contains(Regex("""/\d+-""")) && !href.endsWith(".html")) return@forEach
            
            // Lọc 2: Loại bỏ các link điều hướng (pagination, category, tag)
            if (href.contains(Regex("""/page/|/category/|/tag/|join-telegram""", RegexOption.IGNORE_CASE))) return@forEach

            // Lọc 3: Phải có ảnh (đặc trưng của item phim)
            val img = a.selectFirst("img")
            if (img == null) return@forEach

            // Lấy tiêu đề
            val title = a.attr("title").trim().ifBlank { 
                a.selectFirst("h2, h3, h4, .title, .movie-title")?.text()?.trim() ?: a.text().trim() 
            }
            
            // Lọc 4: Tiêu đề phải đủ dài để loại bỏ các link "Next", "Previous", "1", "2"
            if (title.isBlank() || title.length < 8) return@forEach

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
            val doc = app.get(data).document
            val html = doc.html()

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

            // 3. Quét TẤT CẢ link trong vùng nội dung chính (.entry-content)
            // Đây là nơi các site thường giấu link player hoặc AJAX endpoint
            doc.select(".entry-content a, .server a, .btn-play, [data-iframe], [data-link]").forEach { a ->
                val href = a.attr("abs:href").ifBlank { 
                    a.attr("data-iframe").ifBlank { a.attr("data-link") } 
                }
                val text = a.text().trim()
                
                if (href.isNotBlank() && href.startsWith("http") && href != mainUrl) {
                    // Bỏ qua các link rõ ràng là trang tổng hợp download để tránh lỗi 3003
                    if (!text.contains("download", true) && !href.contains(Regex("""neodrive|shrinkme|links/""", RegexOption.IGNORE_CASE))) {
                        if (loadExtractor(href, mainUrl, subtitleCallback, callback)) {
                            emitted = true
                        }
                    }
                }
            }

            if (!emitted) {
                // GỌI LOG Ở ĐÂY ĐỂ ĐẢM BẢO NÓ CHẠY
                VegaLog.e("loadLinks", "No links emitted for: $data", Exception("No embed player or m3u8 found in HTML/JS"))
            }
            
            emitted
        } catch (e: Exception) {
            VegaLog.e("loadLinks", "Critical failure extracting links for: $data", e)
            false
        }
    }
}
