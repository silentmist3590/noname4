package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

class VidBoxProvider : MainAPI() {
    override var mainUrl = "https://vidbox.ac"
    override var name = "VidBox"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 9; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    override val mainPage = mainPageOf(
        "/home" to "Đề xuất",
        "/search?type=movie" to "Phim lẻ",
        "/search?type=tv" to "Phim bộ",
        "/search/anime" to "Anime"
    )

    private data class MediaCard(
        val title: String,
        val url: String,
        val poster: String?,
        val year: Int?,
        val type: TvType
    )

    private data class WatchRef(
        val kind: String,
        val id: String,
        val season: Int? = null,
        val episode: Int? = null
    )

    private data class EmbedServer(
        val name: String,
        val url: String
    )

    private fun absoluteUrl(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return ""
        return when {
            value.startsWith("https://", true) || value.startsWith("http://", true) -> value
            value.startsWith("//") -> "https:" + value
            value.startsWith("/") -> mainUrl + value
            else -> mainUrl + "/" + value
        }
    }

    private fun safeText(value: String?): String = value?.trim().orEmpty()

    private fun parseYear(value: String): Int? {
        return Regex("""(?:19|20)\d{2}""").find(value)?.value?.toIntOrNull()
    }

    private fun cardFromAnchor(anchor: org.jsoup.nodes.Element): MediaCard? {
        val href = anchor.attr("href").ifBlank { return null }
        if (href.contains("/watch/")) return null

        val match = Regex("""/(movie|tv|anime)/(\d+)""").find(href) ?: return null
        val kind = match.groupValues[1]
        val image = anchor.selectFirst("img")
        val title = safeText(image?.attr("alt"))
            .ifBlank { safeText(anchor.selectFirst("h2, h3, h4")?.text()) }
            .ifBlank { safeText(anchor.text()).lineSequence().firstOrNull().orEmpty() }
            .ifBlank { return null }

        val fullText = safeText(anchor.text()) + " " + title
        val year = parseYear(fullText)
        val isAnimeMovie = kind == "anime" && fullText.contains("MOVIE", true)
        val type = when {
            kind == "movie" || isAnimeMovie -> TvType.Movie
            kind == "anime" -> TvType.Anime
            else -> TvType.TvSeries
        }
        val poster = sequenceOf(
            image?.attr("data-src"),
            image?.attr("data-lazy-src"),
            image?.attr("src")
        ).map { safeText(it) }.firstOrNull { it.isNotBlank() }?.let { absoluteUrl(it) }

        return MediaCard(title, absoluteUrl(href), poster, year, type)
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val out = LinkedHashMap<String, SearchResponse>()
        val anchors = doc.select("a[href*='/movie/'], a[href*='/tv/'], a[href*='/anime/']")
        for (anchor in anchors) {
            val card = cardFromAnchor(anchor) ?: continue
            if (out.containsKey(card.url)) continue

            val item = when (card.type) {
                TvType.Movie -> newMovieSearchResponse(card.title, card.url, TvType.Movie) {
                    this.posterUrl = card.poster
                    this.year = card.year
                }
                TvType.Anime -> newAnimeSearchResponse(card.title, card.url, TvType.Anime) {
                    this.posterUrl = card.poster
                    this.year = card.year
                }
                else -> newTvSeriesSearchResponse(card.title, card.url, TvType.TvSeries) {
                    this.posterUrl = card.poster
                    this.year = card.year
                }
            }
            out[card.url] = item
        }
        return out.values.toList()
    }

    private fun pageUrl(data: String, page: Int): String {
        val base = absoluteUrl(data)
        if (page <= 1) return base
        val separator = if (base.contains("?")) "&" else "?"
        return base + separator + "page=" + page
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pageUrl(request.data, page)
        val doc = app.get(url, headers = browserHeaders, timeout = 15L).document
        val items = parseCards(doc)
        val hasNext = !request.data.contains("/home") && items.size >= 20
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val out = LinkedHashMap<String, SearchResponse>()

        val urls = listOf(
            mainUrl + "/search?q=" + encoded,
            mainUrl + "/search/anime?q=" + encoded
        )

        for (url in urls) {
            try {
                val doc = app.get(url, headers = browserHeaders, timeout = 15L).document
                parseCards(doc).forEach { item ->
                    out.putIfAbsent(item.url, item)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return out.values.toList()
    }

    private fun pageMeta(doc: Document, selector: String): String {
        return safeText(doc.selectFirst(selector)?.attr("content"))
    }

    private fun watchData(kind: String, id: String, season: Int = 1, episode: Int = 1): String {
        return when (kind) {
            "tv" -> mainUrl + "/watch/tv/" + id + "?s=" + season + "&e=" + episode
            "anime" -> mainUrl + "/watch/anime/" + id + "?ep=" + episode
            else -> mainUrl + "/watch/movie/" + id
        }
    }

    private fun buildEpisodes(doc: Document, kind: String, id: String, bodyText: String): List<Episode> {
        val visibleEpisodeNumbers = doc.select("h2, h3, h4").mapNotNull { element ->
            Regex("""(?i)Episode\s*(\d+)""").find(element.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.distinct().sorted()

        val season = Regex("""(?i)Season\s*(\d+)""").find(bodyText)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

        val declaredCount = Regex("""(?i)Episodes?\s*(\d+)""").find(bodyText)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val count = when {
            visibleEpisodeNumbers.isNotEmpty() -> visibleEpisodeNumbers.maxOrNull() ?: 1
            declaredCount != null -> declaredCount
            else -> 1
        }.coerceIn(1, 1200)

        val out = ArrayList<Episode>(count)
        for (number in 1..count) {
            val data = watchData(kind, id, season, number)
            out.add(newEpisode(data) {
                this.name = "Tập " + number
                this.season = season
                this.episode = number
            })
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse? {
        val match = Regex("""/(movie|tv|anime)/(\d+)""").find(url) ?: return null
        val kind = match.groupValues[1]
        val id = match.groupValues[2]
        val canonicalUrl = mainUrl + "/" + kind + "/" + id
        val doc = try {
            app.get(canonicalUrl, headers = browserHeaders, timeout = 15L).document
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }

        val bodyText = doc.text()
        val title = safeText(doc.selectFirst("main h1, h1")?.text())
            .ifBlank { pageMeta(doc, "meta[property='og:title']").removePrefix("Watch ").substringBefore(" (") }
            .ifBlank { safeText(doc.title()).substringBefore(" (") }
            .ifBlank { return null }

        val plot = pageMeta(doc, "meta[property='og:description']")
            .ifBlank { pageMeta(doc, "meta[name=description]") }
            .ifBlank { bodyText.take(700).takeIf { it.length > 40 }.orEmpty() }

        val poster = pageMeta(doc, "meta[property='og:image']")
            .ifBlank { doc.selectFirst("main img[alt], img[alt]")?.let { it.attr("src") }.orEmpty() }
            .takeIf { it.isNotBlank() }
            ?.let { absoluteUrl(it) }

        val backdrop = doc.select("img[src]")
            .map { it.attr("src") }
            .firstOrNull { it.contains("w1280") || it.contains("backdrop") }
            ?.let { absoluteUrl(it) }

        val year = parseYear(
            pageMeta(doc, "meta[property='video:release_date']") + " " +
                pageMeta(doc, "meta[property='og:title']") + " " + bodyText.take(300)
        )

        val tags = doc.select("a[href*='genre'], a[href*='with_genres']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val animeMovie = kind == "anime" &&
            Regex("""(?i)Format\s*MOVIE""").containsMatchIn(bodyText)

        if (kind == "movie" || animeMovie) {
            val data = watchData(kind, id)
            return newMovieLoadResponse(title, canonicalUrl, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.tags = tags
                this.comingSoon = false
            }
        }

        val episodes = buildEpisodes(doc, kind, id, bodyText)
        val type = if (kind == "anime") TvType.Anime else TvType.TvSeries
        return newTvSeriesLoadResponse(title, canonicalUrl, type, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            this.tags = tags
            this.showStatus = if (bodyText.contains("finished", true) || bodyText.contains("ended", true)) {
                ShowStatus.Completed
            } else {
                ShowStatus.Ongoing
            }
            this.comingSoon = false
        }
    }

    private fun parseWatchRef(data: String): WatchRef? {
        val uri = runCatching { URI(data) }.getOrNull()
        val path = uri?.path ?: data.substringBefore("?")
        val match = Regex("""/watch/(movie|tv|anime)/(\d+)""").find(path) ?: return null
        val kind = match.groupValues[1]
        val id = match.groupValues[2]
        val query = data.substringAfter("?", "")
        val season = Regex("""(?:^|&)s=(\d+)""").find(query)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val episode = if (kind == "anime") {
            Regex("""(?:^|&)ep=(\d+)""").find(query)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } else {
            Regex("""(?:^|&)e=(\d+)""").find(query)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
        return WatchRef(kind, id, season, episode)
    }

    private suspend fun startOfficialWatch(ref: WatchRef, returnTo: String) {
        val payload = JSONObject()
            .put("type", ref.kind)
            .put("id", ref.id)
            .put("context", "start")
            .put("returnTo", returnTo)

        if (ref.kind == "tv") {
            payload.put("season", ref.season ?: 1)
            payload.put("episode", ref.episode ?: 1)
        } else if (ref.kind == "anime") {
            payload.put("episode", ref.episode ?: 1)
        }

        try {
            app.post(
                mainUrl + "/api/watch/start",
                headers = browserHeaders + mapOf(
                    "Content-Type" to "application/json",
                    "Origin" to mainUrl,
                    "Referer" to returnTo
                ),
                requestBody = payload.toString().toRequestBody("application/json".toMediaType()),
                timeout = 10L
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun parseEmbeds(doc: Document): List<EmbedServer> {
        val out = LinkedHashMap<String, EmbedServer>()
        val nodes = doc.select("iframe[src], [title='Video player'][src], [data-original-tag=iframe][src]")
        for (node in nodes) {
            val raw = node.attr("src").trim()
            if (raw.isBlank() || raw.startsWith("cid:", true) ||
                raw.startsWith("about:", true) || raw.startsWith("data:", true)
            ) continue

            val src = absoluteUrl(raw).replace("&amp;", "&")
            if (!src.startsWith("https://") && !src.startsWith("http://")) continue
            val serverName = safeText(node.attr("data-provider-name"))
                .ifBlank { safeText(node.attr("title")) }
                .ifBlank { "VidBox server" }
            out.putIfAbsent(src, EmbedServer(serverName, src))
        }
        return out.values.take(6)
    }

    private fun isDirectMedia(url: String): ExtractorLinkType? {
        val path = runCatching { URI(url).path.lowercase() }.getOrDefault(url.lowercase())
        return when {
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") || path.endsWith(".mkv") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ref = parseWatchRef(data) ?: return false
        val watchUrl = watchData(ref.kind, ref.id, ref.season ?: 1, ref.episode ?: 1)
        val returnTo = mainUrl + "/" + ref.kind + "/" + ref.id

        // This is the same public watch-start action invoked by VidBox's Play control.
        // No CAPTCHA/security check is bypassed here.
        startOfficialWatch(ref, returnTo)

        val doc = try {
            app.get(
                watchUrl,
                headers = browserHeaders + mapOf("Referer" to returnTo),
                referer = returnTo,
                timeout = 20L
            ).document
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }

        var emitted = false
        for (server in parseEmbeds(doc)) {
            try {
                val directType = isDirectMedia(server.url)
                if (directType != null) {
                    callback(
                        newExtractorLink(
                            name,
                            name + " • " + server.name,
                            server.url,
                            directType
                        ) {
                            this.referer = watchUrl
                            this.headers = browserHeaders
                        }
                    )
                    emitted = true
                } else {
                    val resolved = withTimeoutOrNull(7_000L) {
                        loadExtractor(server.url, watchUrl, subtitleCallback, callback)
                    } ?: false
                    if (resolved) emitted = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        val pageTitle = safeText(doc.selectFirst("main h1, main h2, h1, h2")?.text())
            .removePrefix("Watch ")
            .replace(Regex("""\s+S\d+E\d+$""", RegexOption.IGNORE_CASE), "")
            .substringBefore(" (")
            .ifBlank { safeText(doc.title()).removePrefix("Watch ").substringBefore(" (") }
            .ifBlank { pageMeta(doc, "meta[property='og:title']").removePrefix("Watch ").substringBefore(" (") }
            .ifBlank { "VidBox" }
        val year = parseYear(
            pageMeta(doc, "meta[property='video:release_date']") + " " +
                pageMeta(doc, "meta[property='og:title']")
        )

        try {
            withTimeoutOrNull(18_000L) {
                VidBoxSubtitleCat.fetch(
                    title = pageTitle,
                    year = year,
                    season = ref.season,
                    episode = ref.episode,
                    subtitleCallback = subtitleCallback
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        return emitted
    }
}
