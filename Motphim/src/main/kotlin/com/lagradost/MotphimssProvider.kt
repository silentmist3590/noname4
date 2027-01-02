package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

class MotphimssProvider : MainAPI() {
    override var mainUrl = "https://ohphim.com"
    override var name = "OhPhim"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to userAgent,
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/phim-le" to "Phim Lẻ",
        "$mainUrl/phim-bo" to "Phim Bộ",
        "$mainUrl/c/chieu-rap" to "Phim Chiếu Rạp",
        "$mainUrl/c/han-quoc" to "Phim Hàn Quốc",
        "$mainUrl/c/trung-quoc" to "Phim Trung Quốc"
    )

    private fun extractRscText(html: String): String {
        val rx = Regex("""self\.__next_f\.push\(\[1,"((?:\\.|[^"\\])*)"\]\)""")
        val sb = StringBuilder()
        for (m in rx.findAll(html)) {
            val raw = m.groupValues[1]
            val decoded = runCatching { JSONArray("[\"$raw\"]").getString(0) }.getOrNull()
            if (decoded != null) sb.append(decoded).append('\n')
        }
        return sb.toString()
    }

    private fun extractBalancedJson(text: String, startPos: Int): String? {
        var i = startPos
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length) return null
        val open = text[i]
        val close = when (open) {
            '{' -> '}'
            '[' -> ']'
            else -> return null
        }
        var depth = 0
        var inStr = false
        var escaped = false
        var j = i
        while (j < text.length) {
            val c = text[j]
            if (inStr) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return text.substring(i, j + 1)
                    }
                }
            }
            j++
        }
        return null
    }

    private fun findQueryDataJson(rsc: String, keyMatch: String): String? {
        val marker = "\"state\":{\"data\":"
        var pos = 0
        while (pos < rsc.length) {
            val idx = rsc.indexOf(marker, pos)
            if (idx == -1) break
            val dataStart = idx + marker.length
            val dataJson = extractBalancedJson(rsc, dataStart)
            if (dataJson != null) {
                val tailEnd = minOf(rsc.length, dataStart + dataJson.length + 500)
                val tail = rsc.substring(dataStart + dataJson.length, tailEnd)
                val qkIdx = tail.indexOf("\"queryKey\":[")
                if (qkIdx != -1) {
                    val qk = extractBalancedJson(tail, qkIdx + "\"queryKey\":".length).orEmpty()
                    if (qk.contains(keyMatch)) return dataJson
                }
                pos = dataStart + dataJson.length
            } else {
                pos = dataStart
            }
        }
        return null
    }

    private fun safeImg(url: String?): String? {
        val u = url?.trim().orEmpty()
        return when {
            u.startsWith("http", ignoreCase = true) -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$mainUrl$u"
            else -> null
        }
    }

    private fun mapQuality(raw: String?): SearchQuality? {
        val q = raw?.uppercase().orEmpty()
        return when {
            q.contains("4K") || q.contains("2160") -> SearchQuality.UHD
            q.contains("1080") || q.contains("FHD") || q.contains("HD") -> SearchQuality.HD
            q.contains("CAM") -> SearchQuality.Cam
            else -> null
        }
    }

    private fun parseMoviesFromRsc(rsc: String): Pair<List<SearchResponse>, Boolean> {
        val results = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        val marker = "\"movies\":["
        var pos = 0
        while (pos < rsc.length) {
            val idx = rsc.indexOf(marker, pos)
            if (idx == -1) break
            val arrText = extractBalancedJson(rsc, idx + "\"movies\":".length)
            if (arrText != null) {
                runCatching {
                    val arr = JSONArray(arrText)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val slug = o.optString("slug").trim()
                        val title = o.optString("name").trim()
                        if (slug.isBlank() || title.isBlank() || !seen.add(slug)) continue
                        val url = "$mainUrl/phim/$slug"
                        val isSeries = o.optString("type").equals("series", ignoreCase = true)
                        val poster = safeImg(o.optString("thumbnail").ifBlank { o.optString("poster") })
                        val year = o.optInt("publish_year", 0).takeIf { it > 1900 }
                        val q = mapQuality(o.optString("quality"))
                        val item = if (isSeries) {
                            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                                this.posterUrl = poster
                                this.year = year
                                this.quality = q
                            }
                        } else {
                            newMovieSearchResponse(title, url, TvType.Movie) {
                                this.posterUrl = poster
                                this.year = year
                                this.quality = q
                            }
                        }
                        results.add(item)
                    }
                }
                pos = idx + marker.length + arrText.length
            } else {
                pos = idx + marker.length
            }
        }
        val hasMore = Regex(""""totalPages"\s*:\s*(\d+)""").find(rsc)
            ?.groupValues?.get(1)?.toIntOrNull()?.let { it > 1 } ?: results.isNotEmpty()
        return results to hasMore
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}?page=$page"
        val html = app.get(url, headers = defaultHeaders, timeout = 25).text
        val rsc = extractRscText(html)
        val (items, hasNext) = parseMoviesFromRsc(rsc)
        val totalPages = Regex(""""totalPages"\s*:\s*(\d+)""").find(rsc)
            ?.groupValues?.get(1)?.toIntOrNull()
        val next = if (totalPages != null) page < totalPages else (hasNext && items.isNotEmpty())
        return newHomePageResponse(
            listOf(HomePageList(request.name, items)),
            hasNext = next
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val html = app.get("$mainUrl/tim-kiem?q=$q", headers = defaultHeaders, timeout = 25).text
        return parseMoviesFromRsc(extractRscText(html)).first
    }

    private fun buildWatchPayload(slug: String, items: List<JSONObject>): String {
        val arr = JSONArray()
        for (it in items) {
            arr.put(
                JSONObject()
                    .put("slug", slug)
                    .put("id", it.optInt("id"))
                    .put("server", it.optString("server").ifBlank { "Server" })
            )
        }
        return arr.toString()
    }

    override suspend fun load(url: String): LoadResponse {
        val slug = url.trimEnd('/').substringAfterLast('/').substringBefore('?')
        val html = app.get(url, headers = defaultHeaders, timeout = 25).text
        val rsc = extractRscText(html)

        val detailJson = findQueryDataJson(rsc, "\"movie-detail\"")
            ?: throw ErrorLoadingException("Không tìm thấy dữ liệu phim từ OhPhim")
        val detail = JSONObject(detailJson)

        val title = detail.optString("name").ifBlank { detail.optString("origin_name") }
        val isSeries = detail.optString("type").equals("series", ignoreCase = true)
        val poster = safeImg(detail.optString("thumbnail").ifBlank { detail.optString("poster") })
        val bg = safeImg(detail.optString("banner_background").ifBlank { detail.optString("poster") })
        val year = detail.optInt("publish_year", 0).takeIf { it > 1900 }
        val plot = Jsoup.parse(detail.optString("description")).text().trim().takeIf { it.isNotBlank() }

        val tags = ArrayList<String>()
        detail.optJSONArray("categories")?.let { cats ->
            for (i in 0 until cats.length()) {
                val n = cats.optJSONObject(i)?.optString("name")?.trim().orEmpty()
                if (n.isNotBlank()) tags.add(n)
            }
        }

        val actors = ArrayList<ActorData>()
        detail.optJSONArray("actors")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                val n = a.optString("name").trim()
                if (n.isNotBlank()) {
                    actors.add(ActorData(Actor(n, safeImg(a.optString("thumbnail")))))
                }
            }
        }

        val epJson = findQueryDataJson(rsc, "\"episodes\",\"by-movie\"")
        val epList = ArrayList<JSONObject>()
        if (epJson != null) {
            runCatching {
                val arr = JSONArray(epJson)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { epList.add(it) }
                }
            }
        }

        if (isSeries) {
            val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
            for (ep in epList) {
                val season = ep.optInt("season_number", 1).takeIf { it > 0 } ?: 1
                val epName = ep.optString("name").trim().ifBlank { ep.optString("slug") }
                val epKey = "$season:${epName.trimStart('0').ifBlank { epName }}"
                grouped.getOrPut(epKey) { ArrayList() }.add(ep)
            }

            val episodes = grouped.values.mapIndexed { idx, group ->
                val first = group.first()
                val season = first.optInt("season_number", 1).takeIf { it > 0 } ?: 1
                val rawName = first.optString("name").trim()
                val epNum = rawName.toIntOrNull()
                    ?: Regex("""(\d+)""").find(rawName)?.groupValues?.get(1)?.toIntOrNull()
                    ?: (idx + 1)
                val durMin = first.optInt("durationSeconds", 0).takeIf { it > 0 }?.div(60)
                newEpisode(buildWatchPayload(slug, group)) {
                    this.name = if (rawName.isNotBlank()) "Tập $rawName" else "Tập $epNum"
                    this.season = season
                    this.episode = epNum
                    this.posterUrl = safeImg(first.optString("poster"))
                    this.runTime = durMin
                }
            }.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = bg
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = actors
            }
        } else {
            val dataPayload = buildWatchPayload(slug, epList)
            return newMovieLoadResponse(title, url, TvType.Movie, dataPayload) {
                this.posterUrl = poster
                this.backgroundPosterUrl = bg
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = actors
            }
        }
    }

    private fun originOf(url: String): String =
        runCatching {
            val u = URI(url)
            "${u.scheme}://${u.authority}"
        }.getOrDefault("")

    private fun extractQueryParam(url: String, key: String): String? {
        val q = url.substringAfter('?', "")
        if (q.isBlank()) return null
        for (pair in q.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == key) {
                return URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return null
    }

    private suspend fun handleStreamVsMov(
        embedUrl: String,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = originOf(embedUrl)
        val hdrs = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$origin/",
            "Origin" to origin
        )
        val html = runCatching {
            app.get(embedUrl, headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/"), timeout = 20).text
        }.getOrNull() ?: return false

        // 1. Phụ đề .vtt từ playerOptions.subtitles
        Regex("""subtitles\s*:\s*(\[[^\]]*\])""").find(html)?.groupValues?.get(1)?.let { subJson ->
            runCatching {
                val arr = JSONArray(subJson)
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val rawUrl = s.optString("url").trim()
                    if (rawUrl.isBlank()) continue
                    val absUrl = runCatching { URI(embedUrl).resolve(rawUrl).toString() }.getOrDefault(rawUrl)
                    val code = s.optString("code").lowercase()
                    val label = when {
                        code.startsWith("vi") -> "Tiếng Việt"
                        code.startsWith("en") -> "English"
                        else -> s.optString("name").ifBlank { code.ifBlank { "Subtitle" } }
                    }
                    subtitleCallback(SubtitleFile(label, absUrl))
                }
            }
        }

        // 2. Lấy master.m3u8 (ưu tiên signedMasterUrl nếu được bật)
        val signed = Regex("""signedMasterUrl\s*:\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1).orEmpty()
        val useSigned = Regex("""enableSignedUrl\s*:\s*true""").containsMatchIn(html) && signed.startsWith("http")
        val baseUrl = Regex("""const\s+baseUrl\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.trimEnd('/') ?: origin
        val hash = Regex("""const\s+videoHash\s*=\s*["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1).orEmpty()

        val masterUrl = when {
            useSigned -> signed
            hash.isNotBlank() -> "$baseUrl/stream/$hash/master.m3u8"
            else -> return false
        }

        val proxied = OhPhimProxy.wrap(masterUrl, hdrs)
        callback(
            newExtractorLink(
                source = name,
                name = "$name • $serverName",
                url = proxied,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = ""
                this.quality = Qualities.Unknown.value
                this.headers = emptyMap()
            }
        )
        return true
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val servers = runCatching { JSONArray(data) }.getOrNull() ?: return false
        var found = false

        for (i in 0 until servers.length()) {
            val sv = servers.optJSONObject(i) ?: continue
            val slug = sv.optString("slug")
            val epId = sv.optInt("id", 0)
            val serverName = sv.optString("server").ifBlank { "Server ${i + 1}" }
            if (slug.isBlank() || epId <= 0) continue

            val watchUrl = "$mainUrl/xem-phim/$slug.$epId"
            val html = runCatching {
                app.get(watchUrl, headers = defaultHeaders, timeout = 20).text
            }.getOrNull() ?: continue

            val watchJson = findQueryDataJson(extractRscText(html), "\"watch\"") ?: continue
            val link = runCatching {
                JSONObject(watchJson).optJSONObject("episode")?.optString("link").orEmpty()
            }.getOrDefault("").trim()
            if (!link.startsWith("http", true)) continue

            when {
                link.contains("streamvsmov.com", ignoreCase = true) -> {
                    if (handleStreamVsMov(link, serverName, subtitleCallback, callback)) {
                        found = true
                    }
                }
                link.contains("player.phimapi.com", ignoreCase = true) -> {
                    val m3u8 = extractQueryParam(link, "url").orEmpty()
                    if (m3u8.startsWith("http", true)) {
                        val alive = runCatching {
                            val r = app.get(m3u8, headers = defaultHeaders, timeout = 10)
                            r.isSuccessful && r.text.contains("#EXTM3U")
                        }.getOrDefault(false)
                        if (alive) {
                            callback(
                                newExtractorLink(
                                    source = name,
                                    name = "$name • $serverName",
                                    url = m3u8,
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = "$mainUrl/"
                                    this.quality = Qualities.Unknown.value
                                    this.headers = defaultHeaders
                                }
                            )
                            found = true
                        }
                    }
                }
                link.contains(".m3u8", ignoreCase = true) -> {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name • $serverName",
                            url = link,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                            this.headers = defaultHeaders
                        }
                    )
                    found = true
                }
                else -> {
                    val ok = runCatching {
                        loadExtractor(link, "$mainUrl/", subtitleCallback, callback)
                    }.getOrDefault(false)
                    if (ok) found = true
                }
            }
        }
        return found
    }
}
