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

// ==========================================================
// CƠ CHẾ QUẢN LÝ API KEY CHO CÁC NGUỒN PHỤ ĐỀ
// ==========================================================
private object VegaKeys {
    const val OPENSUB_API_KEY = "opensub_api_key"
    const val SUBDL_API_KEY = "subdl_api_key"
    const val WYZIE_API_KEY = "wyzie_api_key"
    
    // Fallback public keys (nếu API cho phép dùng không cần key riêng)
    const val OPENSUB_PUBLIC_KEY = "IEC2p9z1B9JQXcq2VlF5QZz0QZz0QZz0" // Thay bằng key public nếu có
    const val SUBDL_PUBLIC_KEY = "public_key" // Thay bằng key public nếu có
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

        val mobileHeaders = headers + ("User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Mobile Safari/537.36")
        val lastResort = runCatching { app.get(url, headers = mobileHeaders, timeout = 20) }.getOrNull()
        
        return if (lastResort != null && lastResort.text.length > 1000 && !CloudflareHelper.isBlockPage(lastResort.text)) {
            org.jsoup.Jsoup.parse(lastResort.text, url)
        } else null
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val baseUrl = request.data.trimEnd('/')
            val url = if (page == 1) {
                if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            } else {
                "$baseUrl/page/$page/"
            }
            val doc = fetchWithCFBypass(url) ?: throw Exception("Failed to fetch document")
            newHomePageResponse(request.name, parseList(doc), hasNext = true)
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

    // ==========================================================
    // CƠ CHẾ LOAD PHỤ ĐỀ 3 LỚP VỚI API KEY
    // ==========================================================
    private suspend fun fetchExternalSubtitles(
        title: String,
        year: Int?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val query = if (year != null) "$title $year" else title
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        
        var viCount = 0
        var enCount = 0
        val maxVi = 2
        val maxEn = 2
        
        val viLangs = listOf("vi", "vie", "vietnamese", "tiếng việt")
        val enLangs = listOf("en", "eng", "english", "tiếng anh")

        fun processSub(name: String, url: String, lang: String) {
            val lowerLang = lang.lowercase()
            val isVi = viLangs.any { lowerLang.contains(it) }
            val isEn = enLangs.any { lowerLang.contains(it) }

            if (isVi && viCount < maxVi) {
                subtitleCallback(SubtitleFile(name, url))
                viCount++
            } else if (isEn && viCount == 0 && enCount < maxEn) {
                subtitleCallback(SubtitleFile(name, url))
                enCount++
            }
        }

        // Đọc API key từ storage của plugin
        val openSubKey = getKey(VegaKeys.OPENSUB_API_KEY) ?: VegaKeys.OPENSUB_PUBLIC_KEY
        val subdlKey = getKey(VegaKeys.SUBDL_API_KEY) ?: VegaKeys.SUBDL_PUBLIC_KEY
        val wyzieKey = getKey(VegaKeys.WYZIE_API_KEY)

        // LỚP 1: OpenSubtitles
        if (openSubKey.isNotBlank()) {
            runCatching {
                val osUrl = "https://api.opensubtitles.com/api/v1/subtitles?query=$encodedQuery"
                val headers = mapOf(
                    "Api-Key" to openSubKey,
                    "Content-Type" to "application/json",
                    "User-Agent" to "VegaProvider v1.0"
                )
                val res = app.get(osUrl, headers = headers, timeout = 10)
                val json = org.json.JSONObject(res.text)
                val data = json.optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val obj = data.getJSONObject(i)
                        val attributes = obj.optJSONObject("attributes")
                        if (attributes != null) {
                            val lang = attributes.optString("language")
                            val files = attributes.optJSONArray("files")
                            if (files != null && files.length() > 0) {
                                val fileId = files.getJSONObject(0).optInt("file_id")
                                val subName = attributes.optString("release") ?: title
                                val downloadUrl = "https://api.opensubtitles.com/api/v1/download?file_id=$fileId"
                                
                                // Gọi API download để lấy link thật
                                val downloadRes = app.get(downloadUrl, headers = headers, timeout = 10)
                                val downloadJson = org.json.JSONObject(downloadRes.text)
                                val link = downloadJson.optString("link")
                                
                                if (link.isNotBlank()) {
                                    processSub(subName, link, lang)
                                }
                            }
                        }
                    }
                }
            }.onFailure { VegaLog.e("OpenSub", "Failed to fetch subtitles", it) }
        }

        // LỚP 2: SubDL
        if (subdlKey.isNotBlank()) {
            runCatching {
                val subdlUrl = "https://api.subdl.com/api/v1/subtitles?api_key=$subdlKey&query=$encodedQuery"
                val res = app.get(subdlUrl, timeout = 10)
                val json = org.json.JSONObject(res.text)
                val subtitles = json.optJSONArray("subtitles")
                if (subtitles != null) {
                    for (i in 0 until subtitles.length()) {
                        val obj = subtitles.getJSONObject(i)
                        val lang = obj.optString("language")
                        val url = obj.optString("url")
                        val name = obj.optString("release") ?: title
                        if (url.isNotBlank()) {
                            processSub(name, url, lang)
                        }
                    }
                }
            }.onFailure { VegaLog.e("SubDL", "Failed to fetch subtitles", it) }
        }

        // LỚP 3: Wyzie Sub
        if (!wyzieKey.isNullOrBlank()) {
            runCatching {
                val wyzieUrl = "https://api.wyzie.com/subtitles?search=$encodedQuery&api_key=$wyzieKey"
                val res = app.get(wyzieUrl, timeout = 10)
                val jsonArray = org.json.JSONArray(res.text)
                for (i in 0 until jsonArray.length()) {
                    val obj = jsonArray.getJSONObject(i)
                    val lang = obj.optString("language")
                    val url = obj.optString("download_url")
                    val name = obj.optString("name") ?: title
                    if (url.isNotBlank()) {
                        processSub(name, url, lang)
                    }
                }
            }.onFailure { VegaLog.e("Wyzie", "Failed to fetch subtitles", it) }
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

            // Lấy tiêu đề và năm để tìm phụ đề bên ngoài
            val title = doc.selectFirst("h1, .entry-title, .movie-title")?.text()?.trim() ?: "Unknown"
            val year = Regex("""\b(19|20)\d{2}\b""").find(doc.text())?.value?.toIntOrNull()

            // Load phụ đề từ chính trang web
            doc.select("track[kind=subtitles], track[kind=captions]").forEach { track ->
                val src = track.attr("abs:src")
                val lang = track.attr("srclang").ifBlank { "Unknown" }
                val label = track.attr("label").ifBlank { lang }
                if (src.isNotBlank()) {
                    subtitleCallback(SubtitleFile(label, src))
                }
            }

            doc.select("a").forEach { a ->
                val href = a.attr("abs:href")
                val text = a.text().trim().lowercase()
                if (href.isNotBlank() && (href.endsWith(".srt") || href.endsWith(".vtt") || href.endsWith(".ass") || 
                    text.contains("subtitle") || text.contains("vietsub") || text.contains("phụ đề"))) {
                    
                    val lang = when {
                        text.contains("vietsub") || text.contains("vietnamese") || text.contains("tiếng việt") -> "Vietnamese"
                        text.contains("english") || text.contains("eng") || text.contains("anh") -> "English"
                        else -> "Unknown"
                    }
                    subtitleCallback(SubtitleFile(lang, href))
                }
            }

            // Load phụ đề từ OpenSub, SubDL, Wyzie
            fetchExternalSubtitles(title, year, subtitleCallback)

            // Load video links (IMDb ID mechanism)
            val imdbId = doc.selectFirst("#video-player-module")?.attr("data-videoid")
            if (!imdbId.isNullOrBlank()) {
                val servers = listOf(
                    "https://geffe448mik.com/play/$imdbId",
                    "https://vidsrc.sh/embed/movie/$imdbId",
                    "https://2embed.cc/embed/$imdbId"
                )
                for (server in servers) {
                    if (loadExtractor(server, mainUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }

            // Fallback: quét iframe và data-attributes
            if (!emitted) {
                doc.select("iframe, source, video").forEach { el ->
                    val src = el.attr("abs:src").ifBlank { el.attr("abs:data-src") }.ifBlank { el.attr("abs:data-lazy-src") }
                    if (src.isNotBlank() && src.startsWith("http") && !src.contains("neodrive", true)) {
                        if (loadExtractor(src, mainUrl, subtitleCallback, callback)) {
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
