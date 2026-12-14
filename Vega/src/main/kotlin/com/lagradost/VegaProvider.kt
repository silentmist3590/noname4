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
    override var mainUrl = "https://1vegamovie.co"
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

        // CÁCH 1: Tìm qua các thẻ heading chứa link (Cấu trúc phổ biến nhất của site này)
        doc.select("h2 a, h3 a, h4 a, .title a, .movie-title a").forEach { a ->
            val href = a.attr("abs:href")
            if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
            
            // Lọc sơ bộ: link phải trông giống trang chi tiết phim (có /id- hoặc .html)
            if (!href.contains(Regex("""/\d+-""")) && !href.endsWith(".html")) return@forEach

            val title = a.text().trim().ifBlank { a.attr("title").trim() }
            if (title.isBlank() || title.length < 5) return@forEach

            // Tìm ảnh: thường nằm ở thẻ a ngay trước hoặc trong cùng một container cha
            val container = a.parent()?.parent() ?: a
            val img = container.selectFirst("img") ?: a.selectFirst("img")
            val poster = img?.absUrl("src") ?: img?.absUrl("data-src") ?: img?.absUrl("data-original")

            val year = Regex("""\b(19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()
            val isTv = href.contains("web-series", true) || title.contains(Regex("""Season|Episode|S\d{2}""", RegexOption.IGNORE_CASE))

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

        // CÁCH 2: Fallback nếu cách 1 không tìm thấy, tìm tất cả thẻ <a> có chứa ảnh và có title hợp lệ
        if (items.isEmpty()) {
            doc.select("a").forEach { a ->
                val href = a.attr("abs:href")
                if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
                if (!href.contains(Regex("""/\d+-""")) && !href.endsWith(".html")) return@forEach

                val img = a.selectFirst("img")
                val title = a.attr("title").trim().ifBlank { a.text().trim() }
                
                if (img != null && title.length >= 5) {
                    val poster = img.absUrl("src").ifBlank { img.absUrl("data-src") }
                    val year = Regex("""\b(19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()
                    val isTv = title.contains(Regex("""Season|Episode|S\d{2}""", RegexOption.IGNORE_CASE))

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
            }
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
            
            val isTv = url.contains("web-series", true) || url.contains("season", true) || 
                       doc.select("a").count { it.text().contains(Regex("""(E\d+|Episode|Tập|Season|S\d{2})""", RegexOption.IGNORE_CASE)) } > 2

            if (isTv) {
                val eps = mutableListOf<Episode>()
                val seen = HashSet<String>()
                
                doc.select("a").forEach { a ->
                    val epUrl = a.attr("abs:href")
                    val epName = a.text().trim()
                    if (epUrl.isNotBlank() && seen.add(epUrl) && epName.contains(Regex("""\d+p|Download|Server""", RegexOption.IGNORE_CASE))) {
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

            // Quét tất cả các thẻ <a> để tìm link download/server
            doc.select("a").forEach { a ->
                val text = a.text().trim()
                val href = a.attr("abs:href")
                
                if (href.isNotBlank() && (text.contains("Download", true) || text.contains("Server", true) || text.contains(Regex("""\d+p""")))) {
                    
                    // 1. Nếu là link video trực tiếp
                    if (href.contains(Regex("""\.(mp4|mkv|avi|mov|m3u8)""", RegexOption.IGNORE_CASE))) {
                        callback(newExtractorLink(name, text, href, ExtractorLinkType.VIDEO) {
                            referer = mainUrl
                            quality = getQualityFromText(text)
                        })
                        emitted = true
                    } else {
                        // 2. Thử dùng loadExtractor mặc định của CloudStream
                        val extracted = runCatching {
                            loadExtractor(href, mainUrl, subtitleCallback, callback)
                        }.getOrDefault(false)
                        
                        if (extracted) {
                            emitted = true
                        } else {
                            // 3. FALLBACK QUAN TRỌNG: Nếu loadExtractor thất bại nhưng đây là link host quen thuộc, 
                            // vẫn thêm vào dưới dạng link thô để người dùng có thể thử mở bằng trình phát ngoài
                            if (href.contains(Regex("""(neodrive|drive\.google|links/|filepress|gdflix|hubcloud)""", RegexOption.IGNORE_CASE))) {
                                callback(newExtractorLink(name, "$text (External)", href, ExtractorLinkType.VIDEO) {
                                    referer = mainUrl
                                    quality = getQualityFromText(text)
                                })
                                emitted = true
                            }
                        }
                    }
                }
            }

            // 4. Quét thêm iframe nếu có
            doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                if (src.isNotBlank()) {
                    runCatching {
                        if (loadExtractor(src, mainUrl, subtitleCallback, callback)) emitted = true
                    }
                }
            }

            if (!emitted) {
                VegaLog.e("loadLinks", "No links emitted for: $data", Exception("No extractors matched"))
            }
            
            emitted
        } catch (e: Exception) {
            VegaLog.e("loadLinks", "Critical failure extracting links for: $data", e)
            false
        }
    }

    private fun getQualityFromText(text: String): Int {
        return when {
            text.contains("2160p", true) || text.contains("4k", true) -> 2160
            text.contains("1080p", true) -> 1080
            text.contains("720p", true) -> 720
            text.contains("480p", true) -> 480
            else -> 1080
        }
    }
}
