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

class VegaProvider : MainAPI() {
    override var mainUrl = "https://vegamoviee.co.in"
    override var name = "Vega"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Recent Updates",
        "$mainUrl/page/%d/" to "All Movies",
        "$mainUrl/web-series/" to "Web Series",
        "$mainUrl/dual-audio/" to "Dual Audio"
    )

    private suspend fun fetchWithCFBypass(url: String): Document? {
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,vi;q=0.8",
            "Referer" to mainUrl
        )

        val response = runCatching { app.get(url, headers = headers, timeout = 20) }.getOrNull()
        if (response != null) {
            val html = response.text
            if (html.length > 1000 && !CloudflareHelper.isBlockPage(html)) {
                return org.jsoup.Jsoup.parse(html, url)
            }
        }

        val doc = CloudflareHelper.webViewFetch(url, mainUrl)
        if (doc != null) return doc

        val mobileHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 13; SM-S908B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,vi;q=0.8",
            "Referer" to mainUrl
        )
        val lastResort = runCatching { app.get(url, headers = mobileHeaders, timeout = 20) }.getOrNull()
        
        return if (lastResort != null && lastResort.text.length > 1000 && !CloudflareHelper.isBlockPage(lastResort.text)) {
            org.jsoup.Jsoup.parse(lastResort.text, url)
        } else {
            VegaLog.e("Fetch", "All bypass methods failed for: $url")
            null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val baseUrl = request.data.trimEnd('/')
            val url = if (page == 1) {
                if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            } else {
                "$baseUrl/page/$page/"
            }
            
            val doc = fetchWithCFBypass(url) ?: throw Exception("Failed to fetch document for: $url")
            val items = parseList(doc, isSearch = false)
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Exception) {
            VegaLog.e("getMainPage", "Failed to load ${request.name} page $page", e)
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun parseList(doc: Document, isSearch: Boolean = false): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        val seenUrls = HashSet<String>()

        doc.select("a").forEach { a ->
            val href = a.attr("abs:href")
            if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
            if (href.contains(Regex("""/page/|/category/|/tag/|/author/|join-telegram""", RegexOption.IGNORE_CASE))) return@forEach

            val isValidPost = if (isSearch) {
                href.startsWith(mainUrl) && href.count { it == '/' } >= 3
            } else {
                href.contains(Regex("""/\d+-""")) || href.endsWith(".html")
            }
            
            if (!isValidPost) return@forEach

            val img = a.selectFirst("img")
            val style = a.attr("style")
            var poster = ""
            if (img != null) {
                poster = img.absUrl("src").ifBlank { img.absUrl("data-src") }.ifBlank { img.absUrl("data-original") }
            } else if (style.contains("background-image", true)) {
                val urlMatch = Regex("""url\(['"]?([^'"]+)['"]?\)""").find(style)
                if (urlMatch != null) {
                    poster = urlMatch.groupValues[1]
                    if (!poster.startsWith("http")) poster = "$mainUrl$poster"
                }
            }

            if (poster.isBlank() || !poster.startsWith("http")) return@forEach

            val title = a.attr("title").trim().ifBlank { 
                a.selectFirst("h2, h3, h4, .title, .movie-title, .entry-title")?.text()?.trim() ?: a.text().trim() 
            }
            
            val minTitleLength = if (isSearch) 3 else 8
            if (title.isBlank() || title.length < minTitleLength) return@forEach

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
            val searchUrl = "$mainUrl/?s=$encoded/"
            val doc = fetchWithCFBypass(searchUrl) ?: return emptyList()
            parseList(doc, isSearch = true)
        } catch (e: Exception) {
            VegaLog.e("search", "Search failed for query: $query", e)
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = fetchWithCFBypass(url) ?: return null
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

    // ✅ TẬP TRUNG XỬ LÝ geffe448mik.com
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            var emitted = false
            val doc = fetchWithCFBypass(data) ?: return false
            val logBuilder = StringBuilder()
            val emittedUrls = mutableListOf<String>()

            val imdbId = doc.selectFirst("#video-player-module")?.attr("data-videoid")
            
            if (!imdbId.isNullOrBlank()) {
                logBuilder.append("🎯 Found IMDb ID: $imdbId\n")
                
                // 1. Thử các server embed thông thường trước
                val commonServers = listOf(
                    "https://vidsrc.to/embed/movie/$imdbId",
                    "https://vidsrc.net/embed/movie/$imdbId",
                    "https://2embed.cc/embed/$imdbId"
                )
                
                for (server in commonServers) {
                    logBuilder.append("   - Trying common server: $server\n")
                    if (loadExtractor(server, server, subtitleCallback, callback)) {
                        emittedUrls.add("Common Server Success: $server")
                        emitted = true
                        break
                    }
                }
                
                // 2. NẾU THẤT BẠI, TẬP TRUNG VÀO geffe448mik.com
                if (!emitted) {
                    val targetServer = "https://geffe448mik.com/play/$imdbId"
                    logBuilder.append("   - Common servers failed. Focusing on: $targetServer\n")
                    
                    // Dùng WebView để mở trang này (vượt CF và đợi JS load)
                    val embedDoc = CloudflareHelper.webViewFetch(targetServer, mainUrl)
                    
                    if (embedDoc != null) {
                        val embedHtml = embedDoc.html()
                        logBuilder.append("   - Successfully fetched HTML from $targetServer (Length: ${embedHtml.length})\n")
                        
                        // A. Tìm link video trực tiếp (.m3u8, .mp4) trong toàn bộ HTML
                        val videoRegex = Regex("""(https?://[^"'\s]+?\.(?:m3u8|mp4|mkv)[^"'\s]*)""")
                        val directLinks = videoRegex.findAll(embedHtml).map { it.groupValues[1].replace("\\", "") }.distinct()
                        
                        for (videoUrl in directLinks) {
                            logBuilder.append("   - Found direct video link: $videoUrl\n")
                            callback(newExtractorLink(name, "Geffe Direct", videoUrl, ExtractorLinkType.VIDEO) {
                                referer = targetServer // Quan trọng: Referer phải là trang embed
                                headers = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                                quality = 1080
                            })
                            emittedUrls.add("Geffe Direct: $videoUrl")
                            emitted = true
                        }
                        
                        // B. Tìm trong các thẻ <video>, <source>
                        if (!emitted) {
                            embedDoc.select("video, source").forEach { el ->
                                val src = el.attr("abs:src").ifBlank { el.attr("abs:data-src") }
                                if (src.isNotBlank() && src.startsWith("http")) {
                                    logBuilder.append("   - Found video/source tag: $src\n")
                                    callback(newExtractorLink(name, "Geffe Tag", src, ExtractorLinkType.VIDEO) {
                                        referer = targetServer
                                        headers = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                                        quality = 1080
                                    })
                                    emittedUrls.add("Geffe Tag: $src")
                                    emitted = true
                                }
                            }
                        }
                        
                        // C. Tìm iframe lồng bên trong (có thể nó redirect sang host khác)
                        if (!emitted) {
                            embedDoc.select("iframe").forEach { iframe ->
                                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                                if (src.isNotBlank() && src.startsWith("http")) {
                                    logBuilder.append("   - Found nested iframe: $src\n")
                                    if (loadExtractor(src, targetServer, subtitleCallback, callback)) {
                                        emittedUrls.add("Geffe Nested Iframe: $src")
                                        emitted = true
                                    }
                                }
                            }
                        }
                        
                        // D. Log một đoạn HTML nếu vẫn không tìm thấy gì
                        if (!emitted) {
                            logBuilder.append("   ⚠️ No video links found in Geffe HTML. Snippet: ${embedHtml.take(300).replace("\n", " ")}...\n")
                        }
                    } else {
                        logBuilder.append("   ❌ Failed to fetch HTML from $targetServer via WebView\n")
                    }
                }
            } else {
                logBuilder.append("⚠️ IMDb ID not found in #video-player-module\n")
            }

            // Fallback cuối cùng: Quét iframe trên trang chính
            if (!emitted) {
                doc.select("iframe").forEach { iframe ->
                    val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                    if (src.isNotBlank() && src.startsWith("http") && !src.contains("neodrive", true)) {
                        if (loadExtractor(src, src, subtitleCallback, callback)) {
                            emittedUrls.add("Page Iframe Success: $src")
                            emitted = true
                        }
                    }
                }
            }

            if (emitted) {
                logBuilder.append("✅ Successfully emitted URLs:\n${emittedUrls.distinct().joinToString("\n") { "   - $it" }}\n")
                VegaLog.e("loadLinks", "✅ Success for: $data\n\n$logBuilder")
            } else {
                VegaLog.e("loadLinks", "❌ No links emitted for: $data\n\n$logBuilder")
            }
            
            emitted
        } catch (e: Exception) {
            VegaLog.e("loadLinks", "Critical failure extracting links for: $data", e)
            false
        }
    }
}
