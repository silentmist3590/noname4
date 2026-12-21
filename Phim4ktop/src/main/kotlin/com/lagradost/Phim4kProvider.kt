package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections

class Phim4kProvider(
    private val appContext: Context
) : MainAPI() {

    override var mainUrl = "https://phim4k.top"
    override var name = "Phim4k"
    override val lang = "vi"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val usesWebView = true

    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama
    )

    private data class ServerEntry(val url: String, val label: String)

    // Link rác cố định xuất hiện ở nhiều server, không bao giờ trả về
    private val JUNK_LINKS = setOf(
        "https://bf.333xbet.com/18881999/video888.mp4"
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "vi-VN,vi;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        )

    private val posterRefHeaders: Map<String, String>
        get() = mapOf("Referer" to "$mainUrl/")

    private fun copyToClipboard(label: String, text: String) {
        try {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (t: Throwable) {
            println("Phim4k: copyToClipboard lỗi: ${t.message}")
        }
    }

    private fun originOf(url: String): String {
        return try {
            val u = URI(url)
            val scheme = u.scheme ?: "https"
            val host = u.host ?: return mainUrl
            "$scheme://$host"
        } catch (_: Exception) {
            mainUrl
        }
    }

    private fun resolveUrl(base: String, raw: String): String {
        val u = raw.trim().replace("\\/", "/")
        return when {
            u.isBlank() -> ""
            u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true) -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "${originOf(base)}$u"
            else -> "${originOf(base)}/$u"
        }
    }

    private fun fixUrl(url: String): String = resolveUrl(mainUrl, url)

    private fun safeEmitSub(subtitleCallback: (SubtitleFile) -> Unit, label: String, url: String) {
        if (url.isBlank()) return
        try {
            subtitleCallback(SubtitleFile(label, url))
        } catch (e: LinkageError) {
            println("Phim4k: không gửi được phụ đề ($label): ${e.message}")
        } catch (_: Throwable) {
        }
    }

    private fun formatSubLabel(code: String, fallbackName: String): String {
        val c = code.trim().lowercase()
        val n = fallbackName.trim().lowercase()
        return when {
            c == "vi" || c == "vie" || c.startsWith("vi-") || n.contains("viet") || n.startsWith("vie ") -> "Vietnamese"
            c == "en" || c == "eng" || c.startsWith("en-") || n.contains("eng") -> "English"
            c == "th" || c == "tha" -> "Thai"
            c == "ko" || c == "kor" -> "Korean"
            c == "ja" || c == "jpn" -> "Japanese"
            c == "zh" || c == "zho" || c == "chi" -> "Chinese"
            c == "fr" || c == "fre" || c == "fra" -> "French"
            c == "de" || c == "ger" || c == "deu" -> "German"
            code.isNotBlank() -> code.trim()
            fallbackName.isNotBlank() -> fallbackName.trim().take(24)
            else -> "Subtitle"
        }
    }

    private suspend fun safeGet(
        url: String,
        referer: String = "$mainUrl/",
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutMs: Long = 15_000L
    ): String {
        val headers = defaultHeaders + extraHeaders + mapOf("Referer" to referer)
        return withTimeoutOrNull(timeoutMs) {
            val first = runCatching { app.get(url, headers = headers) }.getOrNull()
            if (first != null && first.code !in 400..499 &&
                !first.text.contains("Just a moment", ignoreCase = true) &&
                first.text.length > 200
            ) {
                return@withTimeoutOrNull first.text
            }
            val second = runCatching {
                app.get(url, headers = headers, interceptor = CloudflareKiller()).text
            }.getOrNull()
            second ?: first?.text ?: ""
        } ?: ""
    }

    /**
     * Kiểm tra thực tế xem URL HLS có trả HTTP 200..299 và nội dung #EXTM3U hay không.
     * Ngăn lỗi ExoPlayer 2004 (HTTP 401/403/404) và 3003 (HTML/JSON thay vì playlist m3u8).
     */
    private suspend fun isPlayableHls(url: String, headers: Map<String, String>): Boolean =
        withContext(Dispatchers.IO) {
            if (url.isBlank() || url in JUNK_LINKS) return@withContext false
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Range", "bytes=0-4095")
                    for ((k, v) in headers) {
                        if (k.isNotBlank() && v.isNotBlank()) setRequestProperty(k, v)
                    }
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    println("Phim4k: Bỏ qua HLS lỗi HTTP $code: ${url.take(120)}")
                    return@withContext false
                }
                val buf = ByteArray(2048)
                val n = conn.inputStream.use { it.read(buf) }
                if (n <= 0) return@withContext false
                val head = String(buf, 0, n, Charsets.UTF_8).trimStart('\uFEFF').trimStart()
                val ok = head.startsWith("#EXTM3U")
                if (!ok) {
                    println("Phim4k: Bỏ qua phản hồi không phải #EXTM3U: ${url.take(120)}")
                }
                ok
            } catch (_: Exception) {
                false
            } finally {
                conn?.disconnect()
            }
        }

    private fun parseHtml(html: String): Document = Jsoup.parse(html, mainUrl)

    // ===== 5 hàng phim trang chủ =====
    override val mainPage = mainPageOf(
        "$mainUrl/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/phim-le" to "Phim Lẻ",
        "$mainUrl/phim-bo" to "Phim Bộ",
        "$mainUrl/phim-chieu-rap" to "Phim Chiếu Rạp",
        "$mainUrl/phim-hot" to "Phim Hot"
    )

    private fun extractPosterUrl(container: Element): String {
        val img = container.selectFirst("a.v-thumbnail img, img") ?: return ""
        val candidates = listOf(
            img.attr("data-src"),
            img.attr("data-original"),
            img.attr("src")
        )
        val raw = candidates.firstOrNull {
            it.isNotBlank() && !it.startsWith("data:image", ignoreCase = true)
        } ?: return ""
        return fixUrl(raw)
    }

    private fun cleanCardTitle(raw: String): String {
        return raw.replace(Regex("""\s+"""), " ").trim()
    }

    private fun extractMovies(html: String): List<SearchResponse> {
        val document = parseHtml(html)

        // Ưu tiên cấu trúc chuẩn phim4k.top: div.sw-item -> h4.item-title a + a.v-thumbnail img
        val cards = document.select("div.sw-item")
        if (cards.isNotEmpty()) {
            val items = cards.mapNotNull { card ->
                val linkEl = card.selectFirst("h4.item-title a[href*=/phim/]")
                    ?: card.selectFirst("a.v-thumbnail[href*=/phim/]")
                    ?: card.selectFirst("a[href*=/phim/]")
                    ?: return@mapNotNull null
                val href = linkEl.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = listOf(
                    card.selectFirst("h4.item-title a")?.text().orEmpty(),
                    card.selectFirst("h4.item-title a")?.attr("title").orEmpty(),
                    card.selectFirst("a.v-thumbnail img")?.attr("alt").orEmpty(),
                    card.selectFirst("div.info a[title]")?.attr("title").orEmpty()
                ).map(::cleanCardTitle).firstOrNull { it.isNotBlank() } ?: return@mapNotNull null

                val poster = extractPosterUrl(card)
                val fullUrl = fixUrl(href)
                val tagsText = card.select("span.tag-small").text()
                val isSeries = tagsText.contains("Tập ", ignoreCase = true) ||
                    Regex("""\(\d+/\d+\)""").containsMatchIn(tagsText)

                if (isSeries) {
                    newTvSeriesSearchResponse(title, fullUrl, TvType.TvSeries) {
                        this.posterUrl = poster.ifBlank { null }
                        this.posterHeaders = posterRefHeaders
                    }
                } else {
                    newMovieSearchResponse(title, fullUrl, TvType.Movie) {
                        this.posterUrl = poster.ifBlank { null }
                        this.posterHeaders = posterRefHeaders
                    }
                }
            }.distinctBy { it.url }
            if (items.isNotEmpty()) return items
        }

        // Fallback an toàn: không bao giờ lấy anchor.text() chứa thẻ <style> bên trong a.v-thumbnail
        return document.select("a.v-thumbnail[href*=/phim/]").mapNotNull { anchor ->
            val href = anchor.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = listOf(
                anchor.selectFirst("img")?.attr("alt").orEmpty(),
                anchor.attr("title")
            ).map(::cleanCardTitle).firstOrNull { it.isNotBlank() } ?: return@mapNotNull null
            val poster = extractPosterUrl(anchor)
            newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
                this.posterUrl = poster.ifBlank { null }
                this.posterHeaders = posterRefHeaders
            }
        }.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val url = "${request.data}/page/$page/"
            val html = safeGet(url)
            if (html.length < 500) return newHomePageResponse(request.name, emptyList())
            val list = extractMovies(html)
            newHomePageResponse(request.name, list, hasNext = list.isNotEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("Phim4k: getMainPage lỗi: ${t.message}")
            newHomePageResponse(request.name, emptyList())
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")

            // 1) API gợi ý tìm kiếm trả trường "thumb" (không phải "poster")
            val apiText = safeGet("$mainUrl/api/?action=search_suggest&q=$encoded")
            val results = mutableListOf<SearchResponse>()
            runCatching {
                val json = JSONObject(apiText)
                val items = json.optJSONArray("items") ?: json.optJSONArray("results")
                if (items != null) {
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        val rawUrl = item.optString("url").ifBlank { item.optString("slug") }.trim()
                        val title = item.optString("name").ifBlank { item.optString("title") }.trim()
                        if (rawUrl.isBlank() || title.isBlank()) continue
                        val href = when {
                            rawUrl.startsWith("http") -> rawUrl
                            rawUrl.startsWith("/") -> "$mainUrl$rawUrl"
                            else -> "$mainUrl/phim/$rawUrl"
                        }
                        val poster = item.optString("thumb")
                            .ifBlank { item.optString("poster") }
                            .ifBlank { item.optString("image") }
                            .trim()
                            .let { if (it.isNotBlank()) fixUrl(it) else "" }
                        val year = item.optInt("year", 0).takeIf { it in 1900..2100 }
                        results.add(
                            newMovieSearchResponse(title, href, TvType.Movie) {
                                this.posterUrl = poster.ifBlank { null }
                                this.posterHeaders = posterRefHeaders
                                this.year = year
                            }
                        )
                    }
                }
            }
            if (results.isNotEmpty()) return results.distinctBy { it.url }

            // 2) Fallback trang tìm kiếm HTML dùng đúng tham số ?q=
            val html = safeGet("$mainUrl/tim-kiem?q=$encoded")
            extractMovies(html)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("Phim4k: search lỗi: ${t.message}")
            emptyList()
        }
    }

    private fun normalizeServerLabel(raw: String): String {
        val clean = raw.replace(Regex("""\s+"""), " ").trim()
        return clean.ifBlank { "Server" }
    }

    // ===== load(): trang chi tiết phim /phim/{slug} =====
    override suspend fun load(url: String): LoadResponse? {
        return try {
            val html = safeGet(url)
            if (html.isBlank()) return null
            val doc = parseHtml(html)

            val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                    ?.substringBefore(" | ")
                    ?.substringBefore(" - ")
                    ?.trim()
                ?: return null

            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?.let(::fixUrl)
            val description = doc.selectFirst("meta[property=og:description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("div.content, div.description, div.noi-dung-phim")?.text()?.trim()

            val bodyText = doc.body()?.text().orEmpty()
            val year = Regex("""Năm\s*:\s*((?:19|20)\d{2})""").find(bodyText)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""-((?:19|20)\d{2})(?:/)?$""").find(url)?.groupValues?.get(1)?.toIntOrNull()

            // ===== Lấy danh sách link "Tập phim / Server" (loại nút "Xem Ngay" trùng lặp) =====
            val serverEntries = doc.select("a[href*=/xem-phim/]").mapNotNull { a ->
                val href = a.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val label = normalizeServerLabel(a.text().ifBlank { a.attr("title") })
                if (label.equals("Xem Ngay", ignoreCase = true)) return@mapNotNull null
                ServerEntry(fixUrl(href), label)
            }.distinctBy { it.url }

            if (serverEntries.isEmpty()) {
                println("Phim4k: load($url) → KHÔNG tìm thấy link /xem-phim/ nào")
                return null
            }

            // Nhóm theo số tập (từ nhãn "Tập 12" hoặc query "tap=tap-001")
            val groups = LinkedHashMap<String, MutableList<ServerEntry>>()
            for (entry in serverEntries) {
                val epFromLabel = Regex("""[Tt]ập\s*(\d+)""").find(entry.label)?.groupValues?.get(1)
                val epFromQuery = Regex("""[?&]tap=(?:tap[-_]?)?(\d+)(?:&|$)""", RegexOption.IGNORE_CASE)
                    .find(entry.url)?.groupValues?.get(1)
                val epNum = (epFromLabel ?: epFromQuery)?.toIntOrNull()?.toString()
                val key = epNum ?: "full"
                groups.getOrPut(key) { mutableListOf() }.add(entry)
            }

            val episodes = groups.entries.mapIndexed { index, (key, servers) ->
                val epNumber = key.toIntOrNull() ?: (index + 1)
                val arr = JSONArray()
                for (srv in servers) {
                    arr.put(
                        JSONObject().apply {
                            put("url", srv.url)
                            put("label", srv.label)
                        }
                    )
                }
                newEpisode(arr.toString()) {
                    this.name = if (key == "full") "Full" else "Tập $key"
                    this.episode = epNumber
                }
            }

            val typeLabel = Regex("""Loại\s*:\s*(Phim\s*Bộ|Phim\s*Lẻ)""", RegexOption.IGNORE_CASE)
                .find(bodyText)?.groupValues?.get(1).orEmpty()
            val isSeries = typeLabel.contains("Bộ", ignoreCase = true) ||
                (!typeLabel.contains("Lẻ", ignoreCase = true) && episodes.size > 1)

            if (!isSeries) {
                val allArr = JSONArray()
                for (srv in serverEntries) {
                    allArr.put(
                        JSONObject().apply {
                            put("url", srv.url)
                            put("label", srv.label)
                        }
                    )
                }
                newMovieLoadResponse(title, url, TvType.Movie, allArr.toString()) {
                    this.posterUrl = poster
                    this.posterHeaders = posterRefHeaders
                    this.plot = description
                    this.year = year
                }
            } else {
                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.posterHeaders = posterRefHeaders
                    this.plot = description
                    this.year = year
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("Phim4k: load lỗi: ${t.message}")
            null
        }
    }

    private fun extractRxPlayerData(html: String): JSONObject? {
        return try {
            val raw = parseHtml(html).selectFirst("script#rx-player-data")?.html() ?: return null
            JSONObject(raw)
        } catch (_: Throwable) {
            null
        }
    }

    private fun cleanDisplayLabel(serverLabel: String, providerHint: String): String {
        val base = serverLabel.substringBefore(" • ").substringBefore("•").trim()
        return when {
            serverLabel.contains("Thuyết minh", ignoreCase = true) -> "$base Thuyết minh"
            serverLabel.contains("Lồng tiếng", ignoreCase = true) -> "$base Lồng tiếng"
            serverLabel.contains("Phụ đề", ignoreCase = true) -> "$base Phụ đề"
            base.isNotBlank() && !base.equals("Server", ignoreCase = true) -> "$base ($providerHint)"
            else -> providerHint
        }.trim()
    }

    private suspend fun emitVerifiedHls(
        m3u8Url: String,
        displayName: String,
        referer: String,
        origin: String,
        emittedLinks: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (m3u8Url.isBlank() || m3u8Url in JUNK_LINKS) return false
        val headers = mapOf(
            "Referer" to referer,
            "Origin" to origin,
            "User-Agent" to userAgent
        )
        if (!isPlayableHls(m3u8Url, headers)) return false
        if (!emittedLinks.add(m3u8Url)) return true
        callback(
            newExtractorLink(
                source = name,
                name = "$name · $displayName",
                url = m3u8Url,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = referer
                this.headers = headers
            }
        )
        return true
    }

    private suspend fun resolveWatchPage(
        entry: ServerEntry,
        emittedLinks: MutableSet<String>,
        emittedSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        allowWebView: Boolean
    ): Boolean {
        return try {
            val html = safeGet(entry.url, timeoutMs = 12_000L)
            if (html.isBlank()) return false
            val playerData = extractRxPlayerData(html)
            val directM3u8 = playerData?.optString("m3u8")?.trim()?.takeIf { it.isNotBlank() }?.let(::fixUrl)
            val embed = playerData?.optString("embed")?.trim()?.takeIf { it.isNotBlank() }?.let(::fixUrl)

            var found = false
            if (directM3u8 != null && directM3u8 !in JUNK_LINKS) {
                val ok = emitVerifiedHls(
                    directM3u8,
                    cleanDisplayLabel(entry.label, "Direct"),
                    referer = "$mainUrl/",
                    origin = mainUrl,
                    emittedLinks = emittedLinks,
                    callback = callback
                )
                if (ok) found = true
            }

            if (!found && embed != null) {
                found = resolveEmbed(
                    embed = embed,
                    serverLabel = entry.label,
                    emittedLinks = emittedLinks,
                    emittedSubs = emittedSubs,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    allowWebView = allowWebView
                )
            }
            found
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("Phim4k: lỗi resolveWatchPage(${entry.url}): ${t.message}")
            false
        }
    }

    private suspend fun resolveEmbed(
        embed: String,
        serverLabel: String,
        emittedLinks: MutableSet<String>,
        emittedSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        allowWebView: Boolean
    ): Boolean {
        val embedOrigin = originOf(embed)
        return try {
            when {
                // ---- streamvsmov.com: trả master.m3u8 + phụ đề .vtt trực tiếp ----
                embed.contains("streamvsmov.com", ignoreCase = true) -> {
                    val html = safeGet(embed, referer = "$mainUrl/", timeoutMs = 12_000L)
                    if (html.isBlank()) return false

                    val uuid = Regex("""videoHash\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
                        ?: Regex("""/video/([a-zA-Z0-9\-]+)""").find(embed)?.groupValues?.get(1)
                    val enableSigned = Regex("""enableSignedUrl\s*[:=]\s*true""").containsMatchIn(html)
                    val signedUrl = if (enableSigned) {
                        Regex("""signedMasterUrl["']?\s*[:=]\s*["']([^"']+)""").find(html)?.groupValues?.get(1)
                            ?.let { resolveUrl(embed, it) }
                    } else null

                    val masterUrl = signedUrl?.takeIf { it.isNotBlank() }
                        ?: uuid?.let { "$embedOrigin/stream/$it/master.m3u8" }
                        ?: return false

                    val ok = emitVerifiedHls(
                        masterUrl,
                        cleanDisplayLabel(serverLabel, "StreamVSMOV"),
                        referer = embed,
                        origin = embedOrigin,
                        emittedLinks = emittedLinks,
                        callback = callback
                    )

                    if (ok) {
                        Regex("""subtitles\s*:\s*(\[[^\]]*\])""").find(html)?.groupValues?.get(1)?.let { arrText ->
                            runCatching {
                                val arr = JSONArray(arrText)
                                for (i in 0 until arr.length()) {
                                    val sub = arr.optJSONObject(i) ?: continue
                                    val rawSub = sub.optString("url").takeIf { it.isNotBlank() } ?: continue
                                    val fullSub = resolveUrl(embed, rawSub)
                                    if (emittedSubs.add(fullSub)) {
                                        val lbl = formatSubLabel(sub.optString("code"), sub.optString("name"))
                                        safeEmitSub(subtitleCallback, lbl, fullSub)
                                    }
                                }
                            }
                        }
                        return true
                    }
                    if (allowWebView) sniffWithWebView(embed, serverLabel, embed, embedOrigin, emittedLinks, callback) else false
                }

                // ---- watch.asiastream.cc: sniff("slug","uid","md5",...) -> master.txt (HLS) ----
                embed.contains("asiastream.cc", ignoreCase = true) -> {
                    val html = safeGet(embed, referer = "$mainUrl/", timeoutMs = 12_000L)
                    val sniffMatch = Regex("""sniff\s*\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"""")
                        .find(html)
                    if (sniffMatch != null) {
                        val uid = sniffMatch.groupValues[2]
                        val md5 = sniffMatch.groupValues[3]
                        val candidates = listOf(
                            "$embedOrigin/m3u8/$uid/$md5/master.txt?s=1&cache=1",
                            "$embedOrigin/m3u8/$uid/$md5/master.m3u8?s=1&cache=1"
                        )
                        for (master in candidates) {
                            if (emitVerifiedHls(
                                    master,
                                    cleanDisplayLabel(serverLabel, "AsiaStream"),
                                    referer = embed,
                                    origin = embedOrigin,
                                    emittedLinks = emittedLinks,
                                    callback = callback
                                )
                            ) {
                                return true
                            }
                        }
                    }
                    if (allowWebView) {
                        sniffWithWebView(
                            embedUrl = embed,
                            serverLabel = serverLabel,
                            referer = embed,
                            origin = embedOrigin,
                            emittedLinks = emittedLinks,
                            callback = callback,
                            regex = Regex("""master\.(m3u8|txt)""")
                        )
                    } else false
                }

                // ---- playembed.vip: hỗ trợ JSON thường & escape trong Next.js ----
                embed.contains("playembed.vip", ignoreCase = true) -> {
                    val html = safeGet(embed, referer = "$mainUrl/", timeoutMs = 12_000L)
                    val m3u8 = Regex("""\\?"initialM3u8\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]*)*)""")
                        .find(html)?.groupValues?.get(1)
                        ?.replace("\\/", "/")
                        ?.replace("\\u0026", "&")
                    if (!m3u8.isNullOrBlank() && m3u8 !in JUNK_LINKS) {
                        val ok = emitVerifiedHls(
                            m3u8,
                            cleanDisplayLabel(serverLabel, "Playembed"),
                            referer = embed,
                            origin = embedOrigin,
                            emittedLinks = emittedLinks,
                            callback = callback
                        )
                        if (ok) {
                            val subMatch = Regex("""\\?"initialSubtitles\\?"\s*:\s*(\[[^\]]*\])""").find(html)?.groupValues?.get(1)
                            subMatch?.replace("\\\"", "\"")?.replace("\\/", "/")?.let { arrText ->
                                runCatching {
                                    val arr = JSONArray(arrText)
                                    for (i in 0 until arr.length()) {
                                        val sub = arr.optJSONObject(i) ?: continue
                                        val subUrl = sub.optString("url").takeIf { it.isNotBlank() }?.let { resolveUrl(embed, it) } ?: continue
                                        if (emittedSubs.add(subUrl)) {
                                            val lbl = formatSubLabel(sub.optString("lang"), sub.optString("label"))
                                            safeEmitSub(subtitleCallback, lbl, subUrl)
                                        }
                                    }
                                }
                            }
                            return true
                        }
                    }
                    if (allowWebView) sniffWithWebView(embed, serverLabel, embed, embedOrigin, emittedLinks, callback) else false
                }

                // ---- player.phimapi.com: chỉ phát khi m3u8 thật sự sống (tránh lỗi 2004/3003) ----
                embed.contains("player.phimapi.com", ignoreCase = true) -> {
                    val m3u8 = Regex("""[?&]url=([^&]+)""").find(embed)?.groupValues?.get(1)
                        ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                    if (!m3u8.isNullOrBlank() && m3u8 !in JUNK_LINKS) {
                        if (emitVerifiedHls(
                                m3u8,
                                cleanDisplayLabel(serverLabel, "PhimAPI"),
                                referer = embed,
                                origin = embedOrigin,
                                emittedLinks = emittedLinks,
                                callback = callback
                            )
                        ) return true
                        if (emitVerifiedHls(
                                m3u8,
                                cleanDisplayLabel(serverLabel, "PhimAPI"),
                                referer = "$mainUrl/",
                                origin = mainUrl,
                                emittedLinks = emittedLinks,
                                callback = callback
                            )
                        ) return true
                    }
                    false
                }

                // ---- Các embed khác (vidsrc.sh, relative kp_play, ...) ----
                else -> {
                    val okBuiltin = runCatching {
                        loadExtractor(embed, "$mainUrl/", subtitleCallback, callback)
                    }.getOrDefault(false)
                    if (okBuiltin) return true
                    if (allowWebView) {
                        sniffWithWebView(embed, serverLabel, embed, embedOrigin, emittedLinks, callback)
                    } else false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("Phim4k: lỗi resolveEmbed($embed): ${t.message}")
            false
        }
    }

    private suspend fun sniffWithWebView(
        embedUrl: String,
        serverLabel: String,
        referer: String,
        origin: String,
        emittedLinks: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        regex: Regex = Regex("""(\.m3u8|master\.txt|\.mp4)""")
    ): Boolean {
        return try {
            val resolver = WebViewResolver(regex)
            val response = app.get(
                embedUrl,
                referer = referer,
                headers = mapOf("User-Agent" to userAgent, "Referer" to referer, "Origin" to origin),
                interceptor = resolver,
                timeout = 18_000
            )
            val videoUrl = response.url
            if (videoUrl.isBlank() || videoUrl == embedUrl || videoUrl in JUNK_LINKS) return false

            val isHls = videoUrl.contains(".m3u8", ignoreCase = true) ||
                videoUrl.contains("master.txt", ignoreCase = true) ||
                videoUrl.contains("/m3u8/", ignoreCase = true)

            if (isHls) {
                emitVerifiedHls(
                    videoUrl,
                    cleanDisplayLabel(serverLabel, "Web"),
                    referer = referer,
                    origin = origin,
                    emittedLinks = emittedLinks,
                    callback = callback
                )
            } else {
                if (!emittedLinks.add(videoUrl)) return true
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name · ${cleanDisplayLabel(serverLabel, "Web")}",
                        url = videoUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer
                        this.headers = mapOf("Referer" to referer, "Origin" to origin, "User-Agent" to userAgent)
                    }
                )
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            println("Phim4k: WebViewResolver lỗi: ${t.message}")
            false
        }
    }

    private fun parseServerEntries(data: String): List<ServerEntry> {
        val out = mutableListOf<ServerEntry>()
        try {
            val arr = JSONArray(data)
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                when (item) {
                    is JSONObject -> {
                        val u = item.optString("url").trim()
                        val lbl = item.optString("label").trim().ifBlank { "SV${i + 1}" }
                        if (u.isNotBlank()) out.add(ServerEntry(fixUrl(u), lbl))
                    }
                    is String -> {
                        if (item.isNotBlank()) out.add(ServerEntry(fixUrl(item), "SV${i + 1}"))
                    }
                }
            }
        } catch (_: Throwable) {
            if (data.contains("/xem-phim/")) {
                out.add(ServerEntry(fixUrl(data), "Server"))
            }
        }
        return out.distinctBy { it.url }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val entries = parseServerEntries(data)
        if (entries.isEmpty()) {
            copyToClipboard("Phim4k Debug", "Không có URL /xem-phim/ hợp lệ trong data = $data")
            return false
        }

        val emittedLinks = Collections.synchronizedSet(HashSet<String>())
        val emittedSubs = Collections.synchronizedSet(HashSet<String>())
        val sem = Semaphore(4)

        // Bước 1: Giải quyết nhanh song song tất cả server trực tiếp (không mở WebView)
        val fastOk = coroutineScope {
            entries.map { entry ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        resolveWatchPage(entry, emittedLinks, emittedSubs, subtitleCallback, callback, allowWebView = false)
                    }
                }
            }.awaitAll()
        }

        var anySuccess = fastOk.any { it }

        // Bước 2: Nếu chưa có link nào sống mới fallback sang WebViewResolver (tối đa 3 server)
        if (!anySuccess) {
            for (entry in entries.take(3)) {
                val ok = resolveWatchPage(entry, emittedLinks, emittedSubs, subtitleCallback, callback, allowWebView = true)
                if (ok) {
                    anySuccess = true
                    break
                }
            }
        }

        println("Phim4k: loadLinks xong -> ${emittedLinks.size} link sống, ${emittedSubs.size} phụ đề")
        return anySuccess
    }
}
