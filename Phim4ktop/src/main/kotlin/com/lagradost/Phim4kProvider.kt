package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Plugin cho phim4k.top
 *
 * GHI CHÚ QUAN TRỌNG (dựa trên dữ liệu nghiên cứu bạn cung cấp, CHƯA kiểm thử thực tế trên app):
 * 1. Cấu trúc "Tập phim / server" trên trang /phim/{slug} chỉ được xác nhận rõ với 1 ví dụ PHIM LẺ
 *    (nhiều server, 1 tập). Với PHIM BỘ (nhiều tập), cách nhóm server theo từng tập dựa trên suy
 *    luận từ nhãn hiển thị (vd "Tập 12") — có thể cần chỉnh lại selector/regex sau khi test thật.
 * 2. "player.phimapi.com": theo tài liệu, fetch trực tiếp link .m3u8 kèm Referer+Origin vẫn bị 401 —
 *    rất có thể cần 1 bước lấy cookie/token qua chính trang player trước. Code dưới đây thử fetch
 *    trực tiếp trước, nếu fail sẽ fallback sang WebViewResolver để trình duyệt ảo tự tải và lộ ra
 *    link thật (giống cơ chế đã dùng cho site khác).
 * 3. "embed2.streamc.xyz" cùng họ với site đã phân tích trước đây (mã hoá AES-GCM, chống truy cập
 *    trực tiếp ngoài iframe) — WebViewResolver có thể KHÔNG sniff được, cần test thật để xác nhận.
 * 4. "vidsrc.sh" dùng chung `loadExtractor()` của CloudStream — nếu bản CloudStream bạn dùng có sẵn
 *    extractor cho vidsrc.sh thì sẽ tự động chạy, nếu không sẽ fallback WebViewResolver.
 * 5. "watch.asiastream.cc" bắt buộc đúng Referer dạng "https://watch.asiastream.cc/watch?v=..."
 *    (trang trả "referer error" nếu thiếu) — đã set đúng trong code.
 * 6. Link rác cố định `https://bf.333xbet.com/18881999/video888.mp4` xuất hiện ở nhiều server —
 *    đã lọc bỏ tuyệt đối, không bao giờ trả về cho người dùng.
 *
 * Vì tài liệu nghiên cứu chưa có ví dụ HTML đầy đủ cho trang danh sách / trang chủ / tìm kiếm,
 * phần selector danh sách phim dùng nhiều candidate + fallback (giống các plugin trước), cần
 * test thật và báo lại nếu danh sách phim rỗng để mình chỉnh selector chính xác.
 */
class Phim4kProvider(
    private val appContext: Context
) : MainAPI() {

    override var mainUrl = "https://phim4k.top"
    override var name = "Phim4k"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val usesWebView = true

    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AsianDrama
    )

    // Link rác cố định xuất hiện ở nhiều server, không bao giờ trả về
    private val JUNK_LINKS = setOf(
        "https://bf.333xbet.com/18881999/video888.mp4"
    )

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

    // ===== Copy clipboard debug (ClipboardLogger) =====
    private fun copyToClipboard(label: String, text: String) {
        try {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (t: Throwable) {
            println("Phim4k: copyToClipboard lỗi: ${t.message}")
        }
    }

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
                first.text.length > 500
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

    // ===== 5 hàng phim trang chủ =====
    override val mainPage = mainPageOf(
        "$mainUrl/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/phim-le" to "Phim Lẻ",
        "$mainUrl/phim-bo" to "Phim Bộ",
        "$mainUrl/phim-chieu-rap" to "Phim Chiếu Rạp",
        "$mainUrl/phim-hot" to "Phim Hot"
    )

    private fun extractPosterUrl(anchor: Element): String {
        val img = anchor.selectFirst("img") ?: return ""
        val raw = img.attr("data-src").ifBlank {
            img.attr("data-original").ifBlank { img.attr("src") }
        }
        return fixUrl(raw)
    }

    private fun extractMovies(html: String): List<SearchResponse> {
        val document = parseHtml(html)
        val selectorCandidates = listOf(
            "a[href^=/phim/]", "a[href*=/phim/]",
            "article a.v-thumbnail", "div.movie-item a", "article.movie-item a"
        )
        for (selector in selectorCandidates) {
            val anchors = document.select(selector)
            if (anchors.isEmpty()) continue
            val items = anchors.mapNotNull { anchor ->
                val href = anchor.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!href.contains("/phim/")) return@mapNotNull null
                val title = anchor.selectFirst("h1, h2, h3, h4, .title, .name")?.text()?.trim()
                    ?: anchor.attr("title").takeIf { it.isNotBlank() }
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
            val url = "${request.data}/page/$page/"
            val html = safeGet(url)
            if (html.length < 500) return newHomePageResponse(request.name, emptyList())
            newHomePageResponse(request.name, extractMovies(html))
        } catch (e: CancellationException) {
            newHomePageResponse(request.name, emptyList())
        } catch (t: Throwable) {
            println("Phim4k: getMainPage lỗi: ${t.message}")
            newHomePageResponse(request.name, emptyList())
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            // API gợi ý tìm kiếm (theo tài liệu nghiên cứu)
            val apiText = safeGet("$mainUrl/api/?action=search_suggest&q=$encoded")
            val results = mutableListOf<SearchResponse>()
            runCatching {
                val json = JSONObject(apiText)
                val items = json.optJSONArray("items") ?: json.optJSONArray("results")
                if (items != null) {
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        val slug = item.optString("slug").ifBlank { item.optString("url") }
                        val title = item.optString("name").ifBlank { item.optString("title") }
                        if (slug.isBlank() || title.isBlank()) continue
                        val href = if (slug.startsWith("http")) slug else "$mainUrl/phim/$slug"
                        results.add(
                            newMovieSearchResponse(title, href, TvType.Movie) {
                                this.posterUrl = item.optString("poster").ifBlank { null }
                            }
                        )
                    }
                }
            }
            if (results.isNotEmpty()) return results

            // Fallback: nếu API không trả JSON dùng được, thử trang tìm kiếm HTML (suy đoán, cần kiểm chứng)
            val html = safeGet("$mainUrl/tim-kiem?keyword=$encoded")
            extractMovies(html)
        } catch (t: Throwable) {
            println("Phim4k: search lỗi: ${t.message}")
            emptyList()
        }
    }

    // ===== load(): trang chi tiết phim /phim/{slug} =====
    override suspend fun load(url: String): LoadResponse? {
        return try {
            val html = safeGet(url)
            val doc = parseHtml(html)

            val title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.substringBefore(" - ")
                ?: doc.selectFirst("h1")?.text()?.trim()
                ?: return null

            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            val description = doc.selectFirst("meta[property=og:description]")?.attr("content")
                ?: doc.selectFirst("div.content, div.description, div.noi-dung-phim")?.text()?.trim()
            val year = Regex("""(19|20)\d{2}""").find(doc.text())?.value?.toIntOrNull()

            val isSeries = html.contains("Phim Bộ", ignoreCase = true) ||
                    html.contains("Tập ", ignoreCase = true)

            // ===== Lấy danh sách link "Tập phim / Server" =====
            val episodeLinks = doc.select("a[href*=/xem-phim/]").mapNotNull { a ->
                val href = a.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val label = a.text().trim().ifBlank { a.attr("title") }
                fixUrl(href) to label
            }.distinctBy { it.first }

            if (episodeLinks.isEmpty()) {
                println("Phim4k: load($url) → KHÔNG tìm thấy link /xem-phim/ nào, kiểm tra lại selector")
                return null
            }

            // Nhóm theo số tập (nếu có) từ nhãn hiển thị, ví dụ "Tập 12" / "Tập 12 - VS1"
            val groups = LinkedHashMap<String, MutableList<String>>()
            for ((href, label) in episodeLinks) {
                val epNum = Regex("""[Tt]ập\s*(\d+)""").find(label)?.groupValues?.get(1)
                val key = epNum ?: "full"
                groups.getOrPut(key) { mutableListOf() }.add(href)
            }

            val episodes = groups.entries.mapIndexed { index, (key, servers) ->
                val epNumber = key.toIntOrNull() ?: (index + 1)
                val data = JSONArray(servers).toString()
                newEpisode(data) {
                    this.name = if (key == "full") "Full" else "Tập $key"
                    this.episode = epNumber
                }
            }

            when {
                !isSeries && episodes.size <= 1 -> {
                    newMovieLoadResponse(title, url, TvType.Movie, episodes.firstOrNull()?.data ?: url) {
                        this.posterUrl = poster
                        this.plot = description
                        this.year = year
                    }
                }
                !isSeries -> {
                    // Phim lẻ nhưng có nhiều "nhóm" (hiếm, phòng hờ) → gộp hết server vào 1 data
                    val allServers = episodeLinks.map { it.first }
                    newMovieLoadResponse(title, url, TvType.Movie, JSONArray(allServers).toString()) {
                        this.posterUrl = poster
                        this.plot = description
                        this.year = year
                    }
                }
                else -> {
                    newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                        this.posterUrl = poster
                        this.plot = description
                        this.year = year
                    }
                }
            }
        } catch (e: CancellationException) {
            null
        } catch (t: Throwable) {
            println("Phim4k: load lỗi: ${t.message}")
            null
        }
    }

    // ===== Trích xuất rx-player-data từ trang /xem-phim/... =====
    private fun extractRxPlayerData(html: String): JSONObject? {
        return try {
            val doc = parseHtml(html)
            val raw = doc.selectFirst("script#rx-player-data")?.html() ?: return null
            JSONObject(raw)
        } catch (t: Throwable) {
            println("Phim4k: extractRxPlayerData lỗi: ${t.message}")
            null
        }
    }

    // ===== Giải quyết 1 URL /xem-phim/... thành ExtractorLink(s) =====
    private suspend fun resolveWatchPage(
        watchUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val log = StringBuilder()
        try {
            log.appendLine("Phim4k: resolveWatchPage $watchUrl")
            val html = safeGet(watchUrl)
            val playerData = extractRxPlayerData(html)

            val directM3u8 = playerData?.optString("m3u8")?.takeIf { it.isNotBlank() }
            val embed = playerData?.optString("embed")?.takeIf { it.isNotBlank() }

            var found = false

            // 1) Link m3u8 trực tiếp nhúng sẵn trong trang
            if (directM3u8 != null && directM3u8 !in JUNK_LINKS) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = directM3u8,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = mapOf("Referer" to "$mainUrl/", "User-Agent" to userAgent)
                    }
                )
                found = true
                log.appendLine("✅ m3u8 trực tiếp: $directM3u8")
            }

            if (embed != null) {
                found = resolveEmbed(embed, watchUrl, subtitleCallback, callback, log) || found
            }

            if (!found) log.appendLine("❌ Không lấy được link nào từ $watchUrl")
            return found
        } catch (t: Throwable) {
            log.appendLine("lỗi resolveWatchPage: ${t.message}")
            return false
        } finally {
            println(log.toString())
        }
    }

    // ===== Giải quyết embed theo từng domain đã biết =====
    private suspend fun resolveEmbed(
        embed: String,
        watchUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        log: StringBuilder
    ): Boolean {
        try {
            when {
                // ---- playembed.vip: JSON render sẵn trong HTML, không cần JS ----
                embed.contains("playembed.vip") -> {
                    val html = safeGet(embed, referer = "$mainUrl/")
                    val m3u8 = Regex(""""initialM3u8"\s*:\s*"([^"]+)"""").find(html)
                        ?.groupValues?.get(1)?.replace("\\/", "/")
                    if (!m3u8.isNullOrBlank() && m3u8 !in JUNK_LINKS) {
                        callback(
                            newExtractorLink(
                                source = name, name = "$name (Playembed)",
                                url = m3u8, type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = embed
                                this.headers = mapOf("Referer" to embed, "User-Agent" to userAgent)
                            }
                        )
                        log.appendLine("✅ playembed.vip m3u8: $m3u8")

                        // Phụ đề (nếu có initialSubtitles)
                        Regex(""""initialSubtitles"\s*:\s*(\[[^\]]*\])""").find(html)?.groupValues?.get(1)
                            ?.let { arrText ->
                                runCatching {
                                    val arr = JSONArray(arrText)
                                    for (i in 0 until arr.length()) {
                                        val sub = arr.optJSONObject(i) ?: continue
                                        val lang = sub.optString("lang").ifBlank { "Unknown" }
                                        val subUrl = sub.optString("url").takeIf { it.isNotBlank() } ?: continue
                                        subtitleCallback(SubtitleFile(lang, subUrl))
                                    }
                                }
                            }
                        return true
                    }
                    log.appendLine("❌ playembed.vip: không tìm thấy initialM3u8")
                    return false
                }

                // ---- player.phimapi.com: m3u8 thật nằm ngay trong query param ?url= ----
                embed.contains("player.phimapi.com") -> {
                    val m3u8 = Regex("""[?&]url=([^&]+)""").find(embed)?.groupValues?.get(1)
                        ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                    if (!m3u8.isNullOrBlank() && m3u8 !in JUNK_LINKS) {
                        // Thử fetch trực tiếp trước (có thể bị 401 theo tài liệu nghiên cứu)
                        val testHeaders = mapOf(
                            "Referer" to embed,
                            "Origin" to "https://player.phimapi.com",
                            "User-Agent" to userAgent
                        )
                        val testCode = runCatching { app.get(m3u8, headers = testHeaders).code }.getOrNull()
                        if (testCode != null && testCode < 400) {
                            callback(
                                newExtractorLink(
                                    source = name, name = "$name (PhimAPI)",
                                    url = m3u8, type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = embed
                                    this.headers = testHeaders
                                }
                            )
                            log.appendLine("✅ player.phimapi.com m3u8 (fetch trực tiếp OK): $m3u8")
                            return true
                        }
                        log.appendLine("⚠️ player.phimapi.com m3u8 fetch trực tiếp lỗi ($testCode) → thử WebViewResolver")
                        return sniffWithWebView(embed, embed, callback, log)
                    }
                    return false
                }

                // ---- watch.asiastream.cc: bắt buộc đúng Referer, cần JS để lộ master.m3u8/master.txt ----
                embed.contains("asiastream.cc") -> {
                    return sniffWithWebView(
                        embed, embed, callback, log,
                        regex = Regex("""master\.(m3u8|txt)"""),
                        extraHeaders = mapOf("Referer" to embed)
                    )
                }

                // ---- embed2.streamc.xyz: cùng họ site mã hoá AES-GCM đã phân tích trước,
                //      WebViewResolver có thể không sniff được — best-effort ----
                embed.contains("streamc.xyz") -> {
                    log.appendLine("⚠️ streamc.xyz: site có cơ chế chống truy cập trực tiếp mạnh, thử best-effort")
                    return sniffWithWebView(embed, embed, callback, log)
                }

                // ---- vidsrc.sh và các domain lạ khác: thử extractor có sẵn của CloudStream trước ----
                else -> {
                    val okViaBuiltin = runCatching {
                        loadExtractor(embed, "$mainUrl/", subtitleCallback, callback)
                    }.getOrDefault(false)
                    if (okViaBuiltin) {
                        log.appendLine("✅ giải quyết được qua loadExtractor() có sẵn: $embed")
                        return true
                    }
                    log.appendLine("⚠️ loadExtractor() không nhận domain này → thử WebViewResolver: $embed")
                    return sniffWithWebView(embed, embed, callback, log)
                }
            }
        } catch (t: Throwable) {
            log.appendLine("lỗi resolveEmbed($embed): ${t.message}")
            return false
        }
    }

    // ===== Fallback chung: sniff .m3u8/.mp4 qua WebViewResolver =====
    private suspend fun sniffWithWebView(
        embedUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        log: StringBuilder,
        regex: Regex = Regex("""\.m3u8|\.mp4"""),
        extraHeaders: Map<String, String> = emptyMap()
    ): Boolean {
        return try {
            val resolver = WebViewResolver(regex)
            val response = app.get(
                embedUrl,
                referer = referer,
                headers = mapOf("User-Agent" to userAgent) + extraHeaders,
                interceptor = resolver,
                timeout = 25_000
            )
            val videoUrl = response.url
            if (videoUrl.isNotBlank() && videoUrl != embedUrl && videoUrl !in JUNK_LINKS) {
                callback(
                    newExtractorLink(
                        source = name, name = name,
                        url = videoUrl,
                        type = if (videoUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer
                        this.headers = mapOf("Referer" to referer, "User-Agent" to userAgent) + extraHeaders
                    }
                )
                log.appendLine("✅ WebViewResolver sniff OK: $videoUrl")
                true
            } else {
                log.appendLine("❌ WebViewResolver không sniff được gì mới cho $embedUrl")
                false
            }
        } catch (t: Throwable) {
            log.appendLine("WebViewResolver lỗi: ${t.message}")
            false
        }
    }

    // ===== loadLinks(): data là JSON array các URL /xem-phim/... (server) của 1 tập =====
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debugLog = StringBuilder()
        fun log(msg: String) {
            println("Phim4k: $msg")
            debugLog.appendLine(msg)
        }

        return try {
            log("=== loadLinks BẮT ĐẦU ===")
            log("data = $data")

            val watchUrls: List<String> = try {
                val arr = JSONArray(data)
                (0 until arr.length()).map { arr.getString(it) }
            } catch (t: Throwable) {
                // data không phải JSON array → coi như 1 URL đơn (hoặc trang /phim/ gốc, fallback)
                if (data.contains("/xem-phim/")) listOf(data) else emptyList()
            }

            if (watchUrls.isEmpty()) {
                log("❌ Không có URL /xem-phim/ hợp lệ trong data")
                copyToClipboard("Phim4k Debug", debugLog.toString())
                return false
            }

            var anySuccess = false
            for (watchUrl in watchUrls) {
                val ok = resolveWatchPage(watchUrl, subtitleCallback, callback)
                anySuccess = anySuccess || ok
            }

            log(if (anySuccess) "✅ HOÀN TẤT: ít nhất 1 server trả được link" else "❌ KHÔNG SERVER NÀO TRẢ ĐƯỢC LINK")
            copyToClipboard("Phim4k Debug", debugLog.toString())
            anySuccess
        } catch (e: CancellationException) {
            log("bị hủy")
            copyToClipboard("Phim4k Debug", debugLog.toString())
            false
        } catch (t: Throwable) {
            log("lỗi: ${t.message}")
            copyToClipboard("Phim4k Debug", debugLog.toString())
            false
        }
    }

    private fun fixUrl(url: String): String {
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
    }
}
