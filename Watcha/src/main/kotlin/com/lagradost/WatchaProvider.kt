package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import java.net.URLEncoder

private object WatchaLog {
    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        val fullMsg = if (throwable != null) "[$tag] $msg ➔ ${throwable.message}" else "[$tag] $msg"
        android.util.Log.e("WatchaPlugin", fullMsg)
        runCatching {
            val ctx = CommonActivity.activity ?: return@runCatching
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("WatchaPlugin_ErrorLog", fullMsg))
        }
    }
}

class WatchaProvider : MainAPI() {
    override var mainUrl = "https://www.watcha.fun"
    override var name = "Watcha"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Trending",
        "$mainUrl/movies" to "Movies",
        "$mainUrl/tv-shows" to "TV Shows",
        "$mainUrl/genres" to "Genres"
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

        return CloudflareHelper.webViewFetch(url, mainUrl)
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
            val items = parseList(doc)
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Exception) {
            WatchaLog.e("getMainPage", "Failed to load ${request.name} page $page", e)
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun parseList(doc: Document): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        val seenUrls = HashSet<String>()

        doc.select("a[href*='/movie/'], a[href*='/tv-show/'], a[href*='/tv/']").forEach { a ->
            val href = a.attr("abs:href")
            if (href.isBlank() || href == mainUrl || seenUrls.contains(href)) return@forEach
            if (!href.contains(Regex("""/(?:movie|tv-show|tv)/"""))) return@forEach

            val img = a.selectFirst("img")
            if (img == null) return@forEach

            val poster = img.absUrl("src").ifBlank { img.absUrl("data-src") }.ifBlank { img.absUrl("data-original") }
            if (poster.isBlank() || !poster.startsWith("http")) return@forEach

            val title = a.attr("title").trim().ifBlank { 
                a.selectFirst("h2, h3, h4, .title")?.text()?.trim() ?: a.text().trim() 
            }
            if (title.isBlank() || title.length < 3) return@forEach

            val year = Regex("""\b(19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()
                ?: Regex("""\b(19|20)\d{2}\b""").find(a.text())?.value?.toIntOrNull()
            
            val isTv = href.contains(Regex("""/(?:tv-show|tv)/"""))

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
            val doc = fetchWithCFBypass("$mainUrl/search?q=$encoded") ?: return emptyList()
            parseList(doc)
        } catch (e: Exception) {
            WatchaLog.e("search", "Search failed for query: $query", e)
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = fetchWithCFBypass(url) ?: return null
            val title = doc.selectFirst("h1, .title")?.text()?.trim() ?: return null
            
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".poster img, .cover img")?.absUrl("src")
                
            val description = doc.selectFirst("meta[name=description]")?.attr("content")
                ?: doc.selectFirst(".synopsis, .description, .plot")?.text()?.trim()
                
            val year = Regex("""\b(19|20)\d{2}\b""").find(doc.text())?.value?.toIntOrNull()
            
            val isTv = url.contains(Regex("""/(?:tv-show|tv)/"""))

            if (isTv) {
                val eps = mutableListOf<Episode>()
                val seen = HashSet<String>()
                
                doc.select(".episode a, .season a, [class*='episode'] a").forEach { a ->
                    val epUrl = a.attr("abs:href")
                    val epName = a.text().trim()
                    if (epUrl.isNotBlank() && seen.add(epUrl)) {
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
            WatchaLog.e("load", "Failed to load details for: $url", e)
            null
        }
    }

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

        val openSubKey = getKey<String>("watcha_opensub_key")
        val subdlKey = getKey<String>("watcha_subdl_key")
        val wyzieKey = getKey<String>("watcha_wyzie_key")
        val subtitleCatKey = getKey<String>("watcha_subtitlecat_key")

        // OpenSubtitles
        if (!openSubKey.isNullOrBlank()) {
            runCatching {
                val osUrl = "https://api.opensubtitles.com/api/v1/subtitles?query=$encodedQuery"
                val headers = mapOf("Api-Key" to openSubKey, "Content-Type" to "application/json")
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
                                val downloadRes = app.get(downloadUrl, headers = headers, timeout = 10)
                                val downloadJson = org.json.JSONObject(downloadRes.text)
                                val link = downloadJson.optString("link")
                                if (link.isNotBlank()) processSub(subName, link, lang)
                            }
                        }
                    }
                }
            }
        }

        // SubDL
        if (!subdlKey.isNullOrBlank()) {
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
                        if (url.isNotBlank()) processSub(name, url, lang)
                    }
                }
            }
        }

        // Wyzie Sub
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
                    if (url.isNotBlank()) processSub(name, url, lang)
                }
            }
        }

        // SubtitleCat (mới bổ sung)
        if (!subtitleCatKey.isNullOrBlank()) {
            runCatching {
                val subtitleCatUrl = "https://www.subtitlecat.com/api/search?query=$encodedQuery&api_key=$subtitleCatKey"
                val res = app.get(subtitleCatUrl, timeout = 10)
                val jsonArray = org.json.JSONArray(res.text)
                for (i in 0 until jsonArray.length()) {
                    val obj = jsonArray.getJSONObject(i)
                    val lang = obj.optString("language")
                    val url = obj.optString("download_url")
                    val name = obj.optString("name") ?: title
                    if (url.isNotBlank()) processSub(name, url, lang)
                }
            }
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
            val videoHeaders = CloudflareHelper.headersOf(mainUrl)

            val title = doc.selectFirst("h1, .title")?.text()?.trim() ?: "Unknown"
            val year = Regex("""\b(19|20)\d{2}\b""").find(doc.text())?.value?.toIntOrNull()

            // Load phụ đề từ trang web
            doc.select("track[kind=subtitles], track[kind=captions]").forEach { track ->
                val src = track.attr("abs:src")
                val lang = track.attr("srclang").ifBlank { "Unknown" }
                val label = track.attr("label").ifBlank { lang }
                if (src.isNotBlank()) subtitleCallback(SubtitleFile(label, src))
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

            // Load phụ đề từ OpenSub, SubDL, Wyzie, SubtitleCat
            fetchExternalSubtitles(title, year, subtitleCallback)

            // Load video links
            doc.select("iframe").forEach { iframe ->
                val src = iframe.attr("abs:src").ifBlank { iframe.attr("abs:data-src") }
                if (src.isNotBlank() && src.startsWith("http")) {
                    if (loadExtractor(src, mainUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }

            val jsContent = doc.select("script").joinToString("\n") { it.data() }
            Regex("""(https?://[^"'\s]+?\.m3u8[^"'\s]*)""").findAll(jsContent).forEach { match ->
                val url = match.groupValues[1].replace("\\", "")
                callback(newExtractorLink(name, "Direct M3U8", url, ExtractorLinkType.M3U8) {
                    referer = mainUrl
                    headers = videoHeaders
                    quality = 1080
                })
                emitted = true
            }

            doc.select(".entry-content a, .server a, .btn-play, [data-iframe], [data-link]").forEach { a ->
                val href = a.attr("abs:href").ifBlank { 
                    a.attr("data-iframe").ifBlank { a.attr("data-link") } 
                }
                val text = a.text().trim()
                if (href.isNotBlank() && href.startsWith("http") && href != mainUrl) {
                    if (!text.contains("download", true)) {
                        if (loadExtractor(href, mainUrl, subtitleCallback, callback)) {
                            emitted = true
                        }
                    }
                }
            }

            if (!emitted) {
                WatchaLog.e("loadLinks", "No links emitted for: $data", Exception("No embed player or m3u8 found"))
            }
            
            emitted
        } catch (e: Exception) {
            WatchaLog.e("loadLinks", "Critical failure extracting links for: $data", e)
            false
        }
    }
}
