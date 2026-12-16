package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.requestCreator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class MephimChillProvider(
    private val appContext: Context
) : MainAPI() {

    // ===== Thông tin cơ bản =====
    override var mainUrl = "https://mephimchill.online"
    override var name = "Mê Phim Chill"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val usesWebView = true

    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama
    )

    // ✅ SỬA LỖI: Cung cấp context cho WebViewResolver của thư viện CloudStream.
    // com.lagradost.api giữ một context holder riêng, khác với CloudStreamApp.
    // Nếu không được set, WebViewResolver sẽ ném "No base context" và silently fail.
    init {
        try {
            val apiClass = Class.forName("com.lagradost.api.ContextHolder")
            val instanceField = apiClass.getDeclaredField("INSTANCE")
            instanceField.isAccessible = true
            val instance = instanceField.get(null)
            val contextField = apiClass.getDeclaredField("context")
            contextField.isAccessible = true
            contextField.set(instance, appContext)
            println("MephimChill: ✅ Đã set context cho com.lagradost.api")
        } catch (e: Exception) {
            println("MephimChill: ⚠️ Không thể set context cho com.lagradost.api: ${e.message}")
        }
    }

    // ===== Header giả lập trình duyệt =====
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "vi-VN,vi;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        )

    // ===== Copy clipboard để debug =====
    private fun copyToClipboard(label: String, text: String) {
        try {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (e: Exception) {
            println("MephimChill: copyToClipboard lỗi: ${e.message}")
        }
    }

    // ===== HTTP an toàn (timeout + CloudflareKiller) =====
    private suspend fun safeGet(
        url: String,
        referer: String = "$mainUrl/",
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val headers = defaultHeaders + extraHeaders + mapOf("Referer" to referer)
        return withTimeoutOrNull(15_000L) {
            val first = runCatching { app.get(url, headers = headers) }.getOrNull()
            if (first != null && first.code !in 400..499 &&
                !first.text.contains("Just a moment", ignoreCase = true) &&
                first.text.length > 1000
            ) {
                return@withTimeoutOrNull first.text
            }
            val second = runCatching {
                app.get(url, headers = headers, interceptor = CloudflareKiller()).text
            }.getOrNull()
            second ?: first?.text ?: ""
        } ?: ""
    }

    private fun parseHtml(html: String): Document = Jsoup.parse(html, mainUrl)

    // ===== 5 hàng phim =====
    override val mainPage = mainPageOf(
        "$mainUrl/the-loai/hanh-dong" to "Hành Động",
        "$mainUrl/the-loai/phim-hai" to "Hài",
        "$mainUrl/the-loai/co-trang" to "Cổ Trang",
        "$mainUrl/the-loai/chien-tranh" to "Chiến Tranh",
        "$mainUrl/the-loai/phim-18" to "Phim 18+"
    )

    // ===== Trích xuất poster =====
    private fun extractPosterUrl(anchor: Element): String {
        val imgs = anchor.select("img")
        if (imgs.isEmpty()) return ""
        val posterImg = imgs.firstOrNull { img ->
            val alt = img.attr("alt").lowercase()
            val cls = img.className().lowercase()
            val src = img.attr("src").lowercase()
            !alt.contains("icon") && !alt.contains("play") &&
                    !cls.contains("play") && !src.contains("play-button")
        } ?: return ""
        val rawUrl = posterImg.attr("data-src").ifBlank {
            posterImg.attr("data-original").ifBlank { posterImg.attr("src") }
        }
        if (rawUrl.isBlank()) return ""
        if (rawUrl.contains("/_next/image") && rawUrl.contains("url=")) {
            val encoded = rawUrl.substringAfter("url=").substringBefore("&")
            try {
                val decoded = URLDecoder.decode(encoded, "UTF-8")
                if (decoded.startsWith("http")) return decoded
            } catch (_: Exception) { }
        }
        return fixUrl(rawUrl)
    }

    // ===== Trích xuất danh sách phim =====
    private fun extractMovies(html: String, label: String): List<SearchResponse> {
        val document = parseHtml(html)
        val selectorCandidates = listOf(
            "a[href^=/phim/]", "a[href*=/phim/]",
            "div.movie-item a", "article.movie-item a", "div.item-movie a"
        )
        for (selector in selectorCandidates) {
            val anchors = document.select(selector)
            if (anchors.isEmpty()) continue
            val items = anchors.mapNotNull { anchor ->
                val href = anchor.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!href.contains("/phim/")) return@mapNotNull null
                val title = anchor.selectFirst(
                    "h1, h2, h3, h4, .title, .name, .movie-title, .text-yellowMain"
                )?.text()?.trim()
                    ?: anchor.text().trim().takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val poster = extractPosterUrl(anchor)
                newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
                    this.posterUrl = poster
                }
            }.distinctBy { it.url }
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = "${request.data}?page=$page"
            val html = safeGet(url)
            if (html.length < 1000) return newHomePageResponse(request.name, emptyList())
            newHomePageResponse(request.name, extractMovies(html, request.name))
        } catch (e: CancellationException) {
            newHomePageResponse(request.name, emptyList())
        } catch (e: Exception) {
            println("MephimChill: getMainPage lỗi: ${e.message}")
            newHomePageResponse(request.name, emptyList())
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val html = safeGet("$mainUrl/tim-kiem?name=$encoded")
            extractMovies(html, "search:$query")
        } catch (e: Exception) {
            emptyList()
        }
    }

    // =====================================================================
    // ===== RSC PAYLOAD PARSING =====
    // =====================================================================

    private fun unescapeJsString(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            try {
                                sb.append(s.substring(i + 2, i + 6).toInt(16).toChar())
                                i += 6
                            } catch (_: Exception) {
                                sb.append(c); i++
                            }
                        } else { sb.append(c); i++ }
                    }
                    else -> { sb.append(s[i + 1]); i += 2 }
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    private fun extractEpisodesArrayText(text: String): String? {
        val marker = "\"episodes\":"
        val startIdx = text.indexOf(marker)
        if (startIdx == -1) return null

        var idx = startIdx + marker.length
        while (idx < text.length && text[idx] != '[') idx++
        if (idx >= text.length) return null

        var depth = 0
        var inString = false
        var escape = false

        for (i in idx until text.length) {
            val c = text[i]
            if (escape) { escape = false; continue }
            if (c == '\\' && inString) { escape = true; continue }
            if (c == '"') { inString = !inString; continue }
            if (inString) continue

            when (c) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return text.substring(idx, i + 1)
                }
            }
        }
        return null
    }

    private fun tryParseEpisodes(jsonText: String): JSONArray? {
        try { return JSONArray(jsonText) } catch (_: Exception) { }
        try {
            val unwrapped = JSONObject("{\"v\":$jsonText}").getString("v")
            return JSONArray(unwrapped)
        } catch (_: Exception) { }
        return null
    }

    private fun extractEpisodesFromHtml(html: String): JSONArray? {
        val pushRegex = Regex("""self\.__next_f\.push\(\[1\s*,\s*"((?:[^"\\]|\\.)*)"\]\)""")
        val chunks = pushRegex.findAll(html).map { it.groupValues[1] }.toList()
        println("MephimChill: tìm thấy ${chunks.size} RSC chunks")

        for (chunk in chunks) {
            val s1 = unescapeJsString(chunk)
            extractEpisodesArrayText(s1)?.let { arrText ->
                tryParseEpisodes(arrText)?.let { arr ->
                    println("MephimChill: parse episodes OK (1 lớp): ${arr.length()} servers")
                    return arr
                }
            }
            val s2 = unescapeJsString(s1)
            if (s2 != s1) {
                extractEpisodesArrayText(s2)?.let { arrText ->
                    tryParseEpisodes(arrText)?.let { arr ->
                        println("MephimChill: parse episodes OK (2 lớp): ${arr.length()} servers")
                        return arr
                    }
                }
            }
        }
        return null
    }

    // ===== load() =====
    override suspend fun load(url: String): LoadResponse? {
        return try {
            val html = safeGet(url)
            val doc = parseHtml(html)

            val title = doc.selectFirst("h1")?.text()?.trim() ?: return null
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst("img.poster, div.poster img")?.let {
                    it.attr("data-src").ifBlank { it.attr("src") }
                }
            val description = doc.selectFirst("meta[name=description]")?.attr("content")
                ?: doc.selectFirst("div.description, div.content, div.plot")?.text()?.trim()
            val year = doc.selectFirst("span.year, a.year")?.text()?.toIntOrNull()

            val episodesArr = extractEpisodesFromHtml(html)
            val episodes = mutableListOf<Episode>()

            if (episodesArr != null) {
                for (i in 0 until episodesArr.length()) {
                    val server = episodesArr.optJSONObject(i) ?: continue
                    val serverName = server.optString("server_name", "Server ${i + 1}")
                    val items = server.optJSONArray("items") ?: continue
                    for (j in 0 until items.length()) {
                        val item = items.optJSONObject(j) ?: continue
                        val itemName = item.optString("name", "FULL")
                        val embed = item.optString("embed").ifBlank {
                            item.optString("embed_url").ifBlank {
                                item.optString("player_url")
                            }
                        }
                        if (embed.isBlank()) continue

                        val epName = if (items.length() == 1) serverName
                                     else "$serverName - $itemName"
                        episodes.add(newEpisode(embed) {
                            this.name = epName
                            this.episode = episodes.size + 1
                        })
                    }
                }
            }

            println("MephimChill: load($url) → ${episodes.size} episodes")

            when {
                episodes.isEmpty() -> {
                    newMovieLoadResponse(title, url, TvType.Movie, url) {
                        this.posterUrl = poster?.let { fixUrl(it) }
                        this.plot = description
                        this.year = year
                    }
                }
                episodes.size == 1 -> {
                    newMovieLoadResponse(title, url, TvType.Movie, episodes[0].data) {
                        this.posterUrl = poster?.let { fixUrl(it) }
                        this.plot = description
                        this.year = year
                    }
                }
                else -> {
                    newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                        this.posterUrl = poster?.let { fixUrl(it) }
                        this.plot = description
                        this.year = year
                    }
                }
            }
        } catch (e: CancellationException) {
            null
        } catch (e: Exception) {
            println("MephimChill: load lỗi: ${e.message}")
            null
        }
    }

    // ===== loadLinks(): WebViewResolver sniff link =====
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debugLog = StringBuilder()
        fun log(msg: String) {
            println("MephimChill: $msg")
            debugLog.appendLine(msg)
        }

        try {
            log("=== loadLinks BẮT ĐẦU ===")
            log("data = $data")

            var embedUrl = data

            val looksLikeEmbed = data.contains("embed.php") ||
                    data.contains("/embed/") ||
                    data.contains("streamc.") ||
                    data.contains("/player")

            if (!looksLikeEmbed && data.startsWith("http")) {
                log("data không giống embed URL → trích xuất từ HTML")
                val html = safeGet(data)
                val arr = extractEpisodesFromHtml(html)
                if (arr != null && arr.length() > 0) {
                    val items = arr.optJSONObject(0)?.optJSONArray("items")
                    if (items != null && items.length() > 0) {
                        val embed = items.optJSONObject(0)?.optString("embed", "") ?: ""
                        if (embed.isNotBlank()) {
                            embedUrl = embed
                            log("trích xuất embed: $embedUrl")
                        }
                    }
                }
            }

            if (embedUrl.isBlank() || !embedUrl.startsWith("http")) {
                log("KHÔNG CÓ EMBED URL HỢP LỆ")
                copyToClipboard("MephimChill Debug", debugLog.toString())
                return false
            }

            // ===== WebViewResolver sniff link =====
            log("WebViewResolver sniff: $embedUrl")

            try {
                val resolver = WebViewResolver(
                    Regex("""eyJ[A-Za-z0-9_\-]+|\.m3u8|\.mp4""")
                )
                val result = resolver.resolveUsingWebView(
                    requestCreator(
                        "GET", embedUrl,
                        headers = mapOf("User-Agent" to userAgent),
                        referer = mainUrl
                    )
                )
                val sniffedRequest = result.first
                val allRequests = result.second

                log("sniff được (first): ${sniffedRequest?.url}")
                log("tổng số request bắt được: ${allRequests.size}")
                allRequests.forEachIndexed { i, r ->
                    log("  req[$i] = ${r.url}")
                }

                val videoUrl = sniffedRequest?.url?.toString()
                if (!videoUrl.isNullOrBlank()) {
                    log("✅ BẮT ĐƯỢC URL: $videoUrl")

                    val isRealVideo = videoUrl.contains(".m3u8") || videoUrl.contains(".mp4")
                    if (isRealVideo) {
                        callback(
                            newExtractorLink(
                                source = name,
                                name = name,
                                url = videoUrl,
                                type = if (videoUrl.contains(".m3u8"))
                                    ExtractorLinkType.M3U8
                                else ExtractorLinkType.VIDEO
                            ) {
                                this.referer = embedUrl
                                this.headers = mapOf(
                                    "Referer" to embedUrl,
                                    "User-Agent" to userAgent
                                )
                            }
                        )
                        log("✅ TRẢ LINK THÀNH CÔNG (.m3u8/.mp4)")
                        copyToClipboard("MephimChill Debug", debugLog.toString())
                        return true
                    } else {
                        log("⚠️ URL bắt được là playlist token (eyJ...), chưa phải link phát được")
                        log("⚠️ Cần phân tích AES-GCM để giải mã (chưa triển khai)")
                    }
                } else {
                    log("❌ Không bắt được URL nào khớp regex")
                    if (allRequests.isEmpty()) {
                        log("⚠️ allRequests rỗng: WebViewResolver có thể đã silent fail vì thiếu context")
                        log("⚠️ Kiểm tra xem context đã được set thành công ở init chưa")
                    }
                }
            } catch (e: Exception) {
                log("WebViewResolver lỗi: ${e.message}")
            }

            log("❌ KHÔNG TRÍCH XUẤT ĐƯỢC LINK")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false

        } catch (e: CancellationException) {
            log("bị hủy")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false
        } catch (e: Exception) {
            log("lỗi: ${e.message}")
            copyToClipboard("MephimChill Debug", debugLog.toString())
            return false
        }
    }

    // ===== Chuẩn hoá URL =====
    private fun fixUrl(url: String): String {
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
    }
}
