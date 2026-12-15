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
        // ✅ THÊM ORIGIN HEADER: Giúp vượt chặn Cloudflare cho các request như Tìm kiếm
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,vi;q=0.8",
            "Referer" to mainUrl,
            "Origin" to mainUrl
        )

        // 1. Thử request chuẩn
        val response = runCatching {
            app.get(url, headers = headers, timeout = 20)
        }.getOrNull()

        if (response != null) {
            val html = response.text
            if (html.length > 1000 && !CloudflareHelper.isBlockPage(html)) {
                return org.jsoup.Jsoup.parse(html, url)
            } else {
                VegaLog.e("Fetch", "Standard request returned block page or short HTML. Length: ${html.length}")
            }
        } else {
            VegaLog.e("Fetch", "Standard request failed (null response or exception) for: $url")
        }

        // 2. Fallback sang WebView
        VegaLog.e("Fetch", "Switching to WebView bypass for: $url")
        val doc = CloudflareHelper.webViewFetch(url, mainUrl)
        if (doc != null) return doc
        
        VegaLog.e("Fetch", "❌ WebView bypass ALSO FAILED or returned null for: $url")

        // 3. LAST RESORT: Thử lại với User-Agent Mobile
        VegaLog.e("Fetch", "Attempting LAST RESORT with Mobile User-Agent...")
        val mobileHeaders = headers + ("User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Mobile Safari/537.36")
        val lastResort = runCatching { 
            app.get(url, headers = mobileHeaders, timeout = 20) 
        }.getOrNull()
        
        if (lastResort != null && lastResort.text.length > 1000 && !CloudflareHelper.isBlockPage(lastResort.text)) {
            VegaLog.e("Fetch", "✅ LAST RESORT SUCCESSFUL with Mobile UA!")
            return org.jsoup.Jsoup.parse(lastResort.text, url)
        }
        
        VegaLog.e("Fetch", "❌ ALL ATTEMPTS FAILED for: $url")
        return null
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val baseUrl = request.data.trimEnd('/')
            val url = if (page == 1) {
                if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            } else {
                "$baseUrl/page/$page/"
            }
            
            val doc = fetchWithCFBypass(url) ?: throw Exception("Failed to fetch document (WebView also failed)")
            
            if (doc.text().contains("cloudflare", true) && doc.text().contains("attention", true)) {
                VegaLog.e("getMainPage", "Still blocked by Cloudflare after all attempts")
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
            val doc = fetchWithCFBypass("$mainUrl/?s=$encoded") ?: return emptyList()
            parseList(doc)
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
                
                doc.select("a").forEach { a ->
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
            val doc = fetchWithCFBypass(data) ?: return false
            val html = doc.html()
            val videoHeaders = CloudflareHelper.headersOf(mainUrl)
            val logBuilder = StringBuilder()

            // 1. Tìm iframe/video/source tags
            val mediaTags = doc.select("iframe, source, video")
            logBuilder.append("📺 Media tags found: ${mediaTags.size}\n")
            mediaTags.forEach { el ->
                val src = el.attr("abs:src").ifBlank { el.attr("abs:data-src") }.ifBlank { el.attr("abs:data-lazy-src") }
                if (src.isNotBlank() && src.startsWith("http")) {
                    logBuilder.append("   - Found src: $src\n")
                    if (loadExtractor(src, mainUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }

            // 2. Quét JS tìm m3u8/mp4 trực tiếp
            val jsContent = doc.select("script").joinToString("\n") { it.data() }
            val m3u8Matches = Regex("""(https?://[^"'\s]+?\.m3u8[^"'\s]*)""").findAll(jsContent).toList()
            logBuilder.append("🎬 Direct M3U8 found in JS: ${m3u8Matches.size}\n")
            m3u8Matches.forEach { match ->
                val url = match.groupValues[1].replace("\\", "")
                logBuilder.append("   - M3U8: $url\n")
                callback(newExtractorLink(name, "Direct M3U8", url, ExtractorLinkType.M3U8) {
                    referer = mainUrl
                    headers = videoHeaders
                    quality = 1080
                })
                emitted = true
            }

            // 3. ✅ QUÉT TẤT CẢ THẺ <a> TRONG TOÀN BỘ TRANG (Cách tiếp cận bao quát nhất)
            var checkedLinks = 0
            doc.select("a").forEach { a ->
                val text = a.text().trim()
                val href = a.attr("abs:href").ifBlank { 
                    a.attr("data-iframe").ifBlank { 
                        a.attr("data-link").ifBlank { a.attr("data-server") } 
                    } 
                }
                
                // Chỉ xử lý các link có dấu hiệu liên quan đến video
                if (href.isNotBlank() && href.startsWith("http") && href != mainUrl) {
                    if (text.contains(Regex("""server|play|watch|download|embed|stream|\d+p|neodrive|vcloud|vegadrive|filebee|fastdl|shrinkme""", RegexOption.IGNORE_CASE)) ||
                        href.contains(Regex("""neodrive|vcloud|vegadrive|filebee|fastdl|shrinkme""", RegexOption.IGNORE_CASE))) {
                        
                        checkedLinks++
                        
                        // Ưu tiên 1: Dùng loadExtractor của CloudStream
                        if (loadExtractor(href, mainUrl, subtitleCallback, callback)) {
                            emitted = true
                        } 
                        // Ưu tiên 2: Nếu là link video trực tiếp
                        else if (href.contains(Regex("""\.(m3u8|mp4|mkv)""", RegexOption.IGNORE_CASE))) {
                            callback(newExtractorLink(name, text, href, ExtractorLinkType.VIDEO) {
                                referer = mainUrl
                                headers = videoHeaders
                                quality = 1080
                            })
                            emitted = true
                        }
                        // Ưu tiên 3: Fallback cho các host trung gian (đôi khi loadExtractor không nhận nhưng vẫn có thể mở được)
                        else if (href.contains(Regex("""neodrive|vcloud|vegadrive|filebee|fastdl|shrinkme""", RegexOption.IGNORE_CASE))) {
                            callback(newExtractorLink(name, "$text (External)", href, ExtractorLinkType.VIDEO) {
                                referer = mainUrl
                                headers = videoHeaders
                                quality = 1080
                            })
                            emitted = true
                        }
                    }
                }
            }
            logBuilder.append("🔗 Total relevant <a> tags checked: $checkedLinks\n")

            // 4. Báo cáo kết quả
            if (!emitted) {
                logBuilder.append("⚠️ HTML Snippet (First 500 chars): ${html.take(500).replace("\n", " ")}...\n")
                VegaLog.e("loadLinks", "❌ No links emitted for: $data\n\n$logBuilder")
            } else {
                VegaLog.e("loadLinks", "✅ Successfully emitted links for: $data\n\n$logBuilder")
            }
            
            emitted
        } catch (e: Exception) {
            VegaLog.e("loadLinks", "Critical failure extracting links for: $data", e)
            false
        }
    }
}
