package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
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
        "/search?type=movie&now_playing=true" to "Phim đang chiếu",
        "/search?type=movie&trending=true" to "Phim lẻ thịnh hành",
        "/search?type=tv&trending=true" to "Phim bộ thịnh hành",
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
        val episode: Int? = null,
        val title: String? = null,
        val year: Int? = null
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

    private fun parseCards(doc: Document, limit: Int = 40): List<SearchResponse> {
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
            if (out.size >= limit) break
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
        val items = parseCards(doc, 40)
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
                parseCards(doc, 50).forEach { item ->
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

    private fun watchData(
        kind: String,
        id: String,
        season: Int = 1,
        episode: Int = 1,
        title: String? = null,
        year: Int? = null
    ): String {
        val base = when (kind) {
            "tv" -> mainUrl + "/watch/tv/" + id + "?s=" + season + "&e=" + episode
            "anime" -> mainUrl + "/watch/anime/" + id + "?ep=" + episode
            else -> mainUrl + "/watch/movie/" + id
        }
        val extras = ArrayList<String>()
        if (!title.isNullOrBlank()) extras.add("title=" + URLEncoder.encode(title, "UTF-8"))
        if (year != null) extras.add("year=" + year)
        if (extras.isEmpty()) return base
        return base + (if (base.contains("?")) "&" else "?") + extras.joinToString("&")
    }

    private fun buildEpisodes(doc: Document, kind: String, id: String, bodyText: String, title: String, year: Int?): List<Episode> {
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
            val data = watchData(kind, id, season, number, title, year)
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
            val data = watchData(kind, id, title = title, year = year)
            return newMovieLoadResponse(title, canonicalUrl, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.tags = tags
                this.comingSoon = false
            }
        }

        val episodes = buildEpisodes(doc, kind, id, bodyText, title, year)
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
        val encodedTitle = Regex("""(?:^|&)title=([^&]*)""").find(query)?.groupValues?.getOrNull(1)
        val title = encodedTitle?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
        val year = Regex("""(?:^|&)year=(\d+)""").find(query)?.groupValues?.getOrNull(1)?.toIntOrNull()

        return WatchRef(kind, id, season, episode, title, year)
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


    /**
     * VidBox's 4K button opens Vidrift. The Vidrift page itself is an iframe
     * wrapper; its own player obtains real MP4/HLS URLs from /api/source/{type}.
     * Reuse that public player flow instead of returning the wrapper iframe as
     * if it were a playable video.
     */
    private suspend fun resolveVidrift(
        ref: WatchRef,
        watchUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (ref.kind != "movie" && ref.kind != "tv") return false

        val embedBase = "https://embed.vidrift.net"
        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        val embedPath = if (ref.kind == "tv") {
            "/embed/tv/" + ref.id + "/" + season + "/" + episode + "?autoplay=true"
        } else {
            "/embed/movie/" + ref.id + "?autoplay=true"
        }
        val embedUrl = embedBase + embedPath

        val pageResponse = try {
            app.get(
                embedUrl,
                headers = browserHeaders + mapOf(
                    "Referer" to watchUrl,
                    "Origin" to mainUrl
                ),
                referer = watchUrl,
                timeout = 10L
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }

        val scriptText = pageResponse.document.select("script")
            .joinToString("\n") { it.data().ifBlank { it.html() } }
        val metaJson = Regex(
            """var\s+embedMeta\s*=\s*(\{.*?\});""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        ).find(scriptText)?.groupValues?.getOrNull(1) ?: return false

        val meta = runCatching { JSONObject(metaJson) }.getOrNull() ?: return false
        val playbackToken = meta.optString("playbackToken").trim()
        if (playbackToken.isBlank()) return false

        val parent = meta.optString("parent").trim().ifBlank { "vidbox.ac" }
        val sourcePath = if (ref.kind == "tv") {
            "tv/" + ref.id + "/" + season + "/" + episode
        } else {
            "movie/" + ref.id
        }
        val sourceUrl = embedBase + "/api/source/" + sourcePath +
            "?token=" + URLEncoder.encode(playbackToken, "UTF-8") +
            "&provider=rigel" +
            "&parent=" + URLEncoder.encode(parent, "UTF-8") +
            "&hevc=0"

        val sourceResponse = try {
            app.get(
                sourceUrl,
                headers = browserHeaders + mapOf(
                    "Referer" to embedUrl,
                    "Origin" to embedBase
                ),
                cookies = pageResponse.cookies,
                referer = embedUrl,
                timeout = 10L
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }

        val sourceData = runCatching { JSONObject(sourceResponse.text) }.getOrNull() ?: return false
        val streams = sourceData.optJSONArray("streams") ?: return false
        var emitted = false
        val maxStreams = minOf(streams.length(), 8)

        for (index in 0 until maxStreams) {
            val stream = streams.optJSONObject(index) ?: continue
            val streamUrl = stream.optString("url").ifBlank { stream.optString("proxyUrl") }.trim()
            if (!streamUrl.startsWith("https://") && !streamUrl.startsWith("http://")) continue

            val streamType = stream.optString("type").lowercase(Locale.ROOT)
            val linkType = isDirectMedia(streamUrl) ?: when {
                streamType.contains("mp4") || streamType.contains("video") -> ExtractorLinkType.VIDEO
                streamType.contains("dash") || streamType.contains("mpd") -> ExtractorLinkType.DASH
                streamType.contains("hls") || streamType.contains("m3u8") -> ExtractorLinkType.M3U8
                else -> continue
            }
            val streamName = stream.optString("name").trim().ifBlank { "Rigel " + (index + 1) }

            callback(
                newExtractorLink(
                    name,
                    name + " • 4K • " + streamName,
                    streamUrl,
                    linkType
                ) {
                    this.referer = embedUrl
                    this.headers = browserHeaders + mapOf("Origin" to embedBase)
                }
            )
            emitted = true
        }

        return emitted
    }

    private fun fallbackServers(ref: WatchRef): List<EmbedServer> {
        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        return when (ref.kind) {
            "movie" -> listOf(
                EmbedServer("Orion", "https://vidsrc.sh/embed/movie/" + ref.id + "?autoplay=1"),
                EmbedServer("Vidfast", "https://vidfast.vc/movie/" + ref.id + "?autoplay=true")
            )
            "tv" -> listOf(
                EmbedServer("Orion", "https://vidsrc.sh/embed/tv/" + ref.id + "/" + season + "/" + episode + "?autoplay=1"),
                EmbedServer("Vidfast", "https://vidfast.vc/tv/" + ref.id + "/" + season + "/" + episode + "?autoplay=true")
            )
            "anime" -> listOf(
                EmbedServer("AniSrc", "https://anisrc.ru/embed/anime/" + ref.id + "/" + episode + "-sub?autoplay=1&autonext=0")
            )
            else -> emptyList()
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
        var emitted = false

        // VidBox's "4K" provider is Vidrift. Resolve its public player API to
        // the MP4/HLS stream URLs instead of passing a JavaScript iframe to ExoPlayer.
        if (ref.kind == "movie" || ref.kind == "tv") {
            try {
                emitted = resolveVidrift(ref, watchUrl, callback)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        // Keep a small fallback list. Do not try Nova here: its current player
        // presents an interactive CAPTCHA gate, which CloudStream must not bypass.
        if (!emitted) {
            for (server in fallbackServers(ref)) {
                try {
                    val resolved = withTimeoutOrNull(5_000L) {
                        loadExtractor(server.url, watchUrl, subtitleCallback, callback)
                    } ?: false
                    if (resolved) {
                        emitted = true
                        break
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }

        // A subtitle lookup is useful only after at least one playable source
        // was resolved. Title/year travel with the playback data so this does
        // not need another request to the VidBox watch page.
        val subtitleTitle = ref.title
        if (emitted && !subtitleTitle.isNullOrBlank()) {
            try {
                withTimeoutOrNull(8_000L) {
                    VidBoxSubtitleCat.fetch(
                        title = subtitleTitle,
                        year = ref.year,
                        season = ref.season,
                        episode = ref.episode,
                        subtitleCallback = subtitleCallback
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        return emitted
    }
}
