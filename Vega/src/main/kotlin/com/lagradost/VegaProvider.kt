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
        "$mainUrl/category/bollywood/" to "Bollywood",
        "$mainUrl/category/hollywood/" to "Hollywood",
        "$mainUrl/category/web-series/" to "Web Series",
        "$mainUrl/category/dual-audio/" to "Dual Audio"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = if (page == 1) request.data else "${request.data}page/$page/"
            val doc = app.get(url).document
            val items = parseList(doc)
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Exception) {
            VegaLog.e("getMainPage", "Failed to load page $page", e)
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun parseList(doc: Document): List<SearchResponse> {
        return doc.select("article, .post-item, .movie-item, .flw-item, .item, .recent-movie").mapNotNull { item ->
            val a = item.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.attr("abs:href")
            if (href.isBlank() || href == mainUrl) return@mapNotNull null
            
            val title = item.selectFirst("h2, h3, .title, .movie-title, h1")?.text()?.trim() 
                ?: a.attr("title").trim().ifBlank { a.text().trim() }
            if (title.isBlank()) return@mapNotNull null
            
            val img = item.selectFirst("img")
            val poster = img?.absUrl("data-src") ?: img?.absUrl("data-original") ?: img?.absUrl("src")
            
            val year = Regex("""\b(19|20)\d{2}\b""").find(item.text())?.value?.toIntOrNull()
            val isTv = href.contains("web-series", true) || href.contains("season", true) || 
                       item.text().contains("Season", true) || item.text().contains("Episode", true)
            
            if (isTv) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                }
            }
        }.distinctBy { it.url }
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
                       doc.select(".entry-content a").count { it.text().contains(Regex("""(E\d+|Episode|Tập|Season)""", RegexOption.IGNORE_CASE)) } > 2

            if (isTv) {
                val eps = mutableListOf<Episode>()
                val seen = HashSet<String>()
                
                doc.select(".entry-content a, .download-links a, .server a").forEach { a ->
                    val epUrl = a.attr("abs:href")
                    val epName = a.text().trim().ifBlank { "Episode ${eps.size + 1}" }
                    if (epUrl.isNotBlank() && seen.add(epUrl) && (epUrl.contains("drive") || epUrl.contains("link") || epName.contains(Regex("""\d+""")))) {
                        eps.add(newEpisode(epUrl) {
                            this.name = epName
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

            // 1. Trích xuất link download/stream trực tiếp
            doc.select(".entry-content a, .download-links a, p a").forEach { a ->
                val text = a.text().trim()
                val href = a.attr("abs:href")
                if (href.isNotBlank() && (text.contains("Download", true) || text.contains("Server", true) || text.contains(Regex("""\d+p""")))) {
                    if (href.contains(Regex("""\.(mp4|mkv|avi|mov|m3u8)""", RegexOption.IGNORE_CASE))) {
                        callback(newExtractorLink(name, text, href, ExtractorLinkType.VIDEO) {
                            referer = mainUrl
                            quality = getQualityFromText(text)
                        })
                        emitted = true
                    } else {
                        runCatching {
                            if (loadExtractor(href, mainUrl, subtitleCallback, callback)) {
                                emitted = true
                            }
                        }
                    }
                }
            }

            // 2. Trích xuất iframe nhúng
            doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                if (src.isNotBlank()) {
                    runCatching {
                        if (loadExtractor(src, mainUrl, subtitleCallback, callback)) {
                            emitted = true
                        }
                    }
                }
            }

            // 3. Regex tìm link video trực tiếp trong script
            val videoPatterns = listOf(
                """file:\s*['"]([^'"]+)['"]""",
                """src:\s*['"]([^'"]+)['"]""",
                """url:\s*['"]([^'"]+)['"]"""
            )
            for (pattern in videoPatterns) {
                Regex(pattern).findAll(html).forEach { match ->
                    val videoUrl = match.groupValues[1]
                    if (videoUrl.contains(Regex("""\.(mp4|mkv|m3u8)""", RegexOption.IGNORE_CASE))) {
                        callback(newExtractorLink(name, "Direct Link", videoUrl, ExtractorLinkType.VIDEO) {
                            referer = mainUrl
                            quality = 1080
                        })
                        emitted = true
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
