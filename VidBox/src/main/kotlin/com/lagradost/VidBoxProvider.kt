package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class VidBoxProvider : MainAPI() {
    override var mainUrl = "https://vidbox.ac"
    override var name = "VidBox"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    // Use a normal full browser request profile. The older Android-TV UA was
    // accepted by /home but VidBox returned empty result documents for /search.
    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "same-origin"
    )

    // VidBox's category routes can return an empty document when requested
    // before a browser-like session has first visited /home. All concurrent
    // home rails wait for this one-time warm-up so the shared HTTP client can
    // retain any session cookies set by the site.
    private val sessionMutex = Mutex()
    @Volatile
    private var siteSessionWarmed = false

    private suspend fun warmSiteSession() {
        if (siteSessionWarmed) return
        sessionMutex.withLock {
            if (!siteSessionWarmed) {
                try {
                    val response = app.get(
                        "$mainUrl/home",
                        headers = browserHeaders,
                        timeout = 25L
                    )
                    VidBoxLogger.stage(
                        "SESSION_WARMUP",
                        "code=${response.code}; bytes=${response.text.length}; " +
                            "title=${response.document.title()}"
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VidBoxLogger.stage("SESSION_WARMUP_ERROR", "GET /home failed", e)
                } finally {
                    // Avoid making every row independently retry a failed warm-up.
                    siteSessionWarmed = true
                }
            }
        }
    }

    // Every home category is rendered as a horizontal poster rail.
    // Use MainPageData explicitly so getMainPage can preserve this layout.
    override val mainPage = mainPageOf(
        MainPageData("Nổi bật", "/home", true),
        MainPageData("Đang chiếu", "/search?type=movie&now_playing=true", true),
        MainPageData("Phim lẻ thịnh hành", "/search?type=movie&trending=true", true),
        MainPageData("Phim bộ thịnh hành", "/search?type=tv&trending=true", true),
        MainPageData("Netflix Originals", "/search?type=tv&watch_provider=8", true),
        MainPageData("Amazon Prime", "/search?type=tv&watch_provider=9", true),
        MainPageData("Apple TV+", "/search?type=tv&watch_provider=350", true),
        MainPageData("Disney+", "/search?type=tv&watch_provider=337", true),
        MainPageData("Phim Ấn Độ", "/search?type=movie&country=IN", true),
        MainPageData("Peacock", "/search?type=tv&watch_provider=386", true),
        MainPageData("Max", "/search?type=tv&watch_provider=1899", true),
        MainPageData("Anime", "/search/anime", true)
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

        // Home page contains hero/CTA anchors before the actual poster card.
        // Accept only a real poster image with an alt title to avoid letting
        // "See More" or "Watch ..." anchors mask the proper card on dedupe.
        val image = anchor.selectFirst("img") ?: return null
        val title = safeText(image.attr("alt"))
            .ifBlank { safeText(anchor.selectFirst("h2, h3, h4")?.text()) }
            .ifBlank { return null }

        val path = runCatching { URI(absoluteUrl(href)).path }.getOrNull()
            ?: href.substringBefore("?")
        val match = Regex("""^/(movie|tv|anime)/(\d+)/?$""").find(path) ?: return null
        val kind = match.groupValues[1]

        val cardText = safeText(anchor.text()) + " " + safeText(anchor.parent()?.text())
        val year = parseYear(cardText)
        val isAnimeMovie = kind == "anime" && cardText.contains("MOVIE", true)
        val type = when {
            kind == "movie" || isAnimeMovie -> TvType.Movie
            kind == "anime" -> TvType.Anime
            else -> TvType.TvSeries
        }

        val posterRaw = sequenceOf(
            image.attr("data-src"),
            image.attr("data-lazy-src"),
            image.attr("data-original"),
            image.attr("src"),
            image.attr("srcset").substringBefore(",").substringBefore(" ").trim()
        ).map { safeText(it) }
            .firstOrNull {
                it.isNotBlank() &&
                    !it.startsWith("data:", true) &&
                    (it.startsWith("https://", true) || it.startsWith("http://", true) || it.startsWith("//"))
            }

        val poster = posterRaw?.let { absoluteUrl(it) }
        return MediaCard(title, absoluteUrl(href), poster, year, type)
    }
    private fun parseCards(doc: Document, limit: Int = 60): List<SearchResponse> {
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

    private fun routeQueryParams(data: String): Map<String, String> {
        return runCatching {
            val rawQuery = URI(absoluteUrl(data)).rawQuery.orEmpty()
            if (rawQuery.isBlank()) return@runCatching emptyMap()
            rawQuery.split("&").mapNotNull { part ->
                val key = part.substringBefore("=", "").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val value = part.substringAfter("=", "")
                URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun discoverApiUrl(data: String, page: Int): String {
        val query = routeQueryParams(data)
        val params = linkedMapOf(
            "type" to (query["type"] ?: "all"),
            "page" to page.toString(),
            "sort" to (query["sort"] ?: "popularity"),
            "genre" to (query["genre"] ?: "all"),
            "year" to (query["year"] ?: "all"),
            "watch_provider" to (query["watch_provider"] ?: "all"),
            "country" to (query["country"] ?: "all"),
            "rating" to (query["rating"] ?: "all"),
            "now_playing" to if (query["now_playing"] == "true") "true" else "false",
            "trending" to if (query["trending"] == "true") "true" else "false"
        )
        query["q"]?.takeIf { it.isNotBlank() }?.let { params["q"] = it }
        val encoded = params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
        return "$mainUrl/api/search/discover?$encoded"
    }

    private fun parseDiscoverResponse(
        body: String,
        defaultType: String,
        limit: Int = 60
    ): Pair<List<SearchResponse>, Int> {
        val root = JSONObject(body)
        val results = root.optJSONArray("results")
        val totalPages = root.optInt("total_pages", 1).coerceAtLeast(1)
        val out = LinkedHashMap<String, SearchResponse>()

        if (results != null) {
            for (index in 0 until minOf(results.length(), limit)) {
                val item = results.optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                if (id.isBlank()) continue

                val mediaType = item.optString("media_type")
                    .ifBlank { defaultType }
                    .lowercase()
                val isTv = mediaType == "tv" || defaultType == "tv"
                val kind = if (isTv) "tv" else "movie"
                val title = item.optString(if (isTv) "name" else "title")
                    .ifBlank {
                        item.optString(if (isTv) "title" else "name")
                    }
                    .trim()
                if (title.isBlank()) continue

                val posterPath = item.optString("poster_path").trim()
                val poster = when {
                    posterPath.isBlank() || posterPath == "null" -> null
                    posterPath.startsWith("https://", true) || posterPath.startsWith("http://", true) -> posterPath
                    else -> "https://image.tmdb.org/t/p/w342" +
                        (if (posterPath.startsWith("/")) posterPath else "/$posterPath")
                }

                val date = if (isTv) {
                    item.optString("first_air_date")
                } else {
                    item.optString("release_date")
                }
                val year = parseYear(date)
                val url = "$mainUrl/$kind/$id"

                val response = if (isTv) {
                    newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year = year
                    }
                } else {
                    newMovieSearchResponse(title, url, TvType.Movie) {
                        this.posterUrl = poster
                        this.year = year
                    }
                }
                out[url] = response
            }
        }

        return out.values.toList() to totalPages
    }

    private fun pageUrl(data: String, page: Int): String {
        val base = absoluteUrl(data)
        if (page <= 1) return base
        val separator = if (base.contains("?")) "&" else "?"
        return base + separator + "page=" + page
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val routePath = request.data.substringBefore("?").trimEnd('/')
        val isHomeRoute = routePath.endsWith("/home")
        val isAnimeRoute = routePath.endsWith("/search/anime")

        try {
            val requestHeaders = browserHeaders + mapOf("Referer" to "$mainUrl/home")

            // Featured and anime pages are currently server-rendered as HTML.
            // Movie/TV category pages are client-rendered, so their raw HTML
            // contains no cards. Read the same JSON API used by VidBox itself.
            if (isHomeRoute || isAnimeRoute) {
                if (isAnimeRoute) warmSiteSession()
                val url = pageUrl(request.data, page)
                val response = app.get(url, headers = requestHeaders, timeout = 25L)
                val html = response.text
                val doc = response.document
                val items = parseCards(doc, 60)
                val hasNext = isAnimeRoute && items.isNotEmpty() && items.size >= 20

                VidBoxLogger.stage(
                    "MAIN_PAGE_HTML",
                    "name=${request.name}; page=$page; code=${response.code}; bytes=${html.length}; " +
                        "title=${doc.title()}; url=$url; parsed=${items.size}; hasNext=$hasNext"
                )
                if (items.isEmpty()) {
                    VidBoxLogger.stage(
                        "MAIN_PAGE_HTML_EMPTY",
                        "name=${request.name}; page=$page; code=${response.code}; " +
                            "bytes=${html.length}; title=${doc.title()}; body=${safeText(doc.body()?.text()).take(240)}"
                    )
                }
                return newHomePageResponse(request, items, hasNext)
            }

            val apiUrl = discoverApiUrl(request.data, page)
            val response = app.get(apiUrl, headers = requestHeaders, timeout = 25L)
            val defaultType = routeQueryParams(request.data)["type"] ?: "all"
            val (items, totalPages) = parseDiscoverResponse(response.text, defaultType, 60)
            val hasNext = items.isNotEmpty() && page < totalPages

            VidBoxLogger.stage(
                "MAIN_PAGE_API",
                "name=${request.name}; page=$page; code=${response.code}; api=$apiUrl; " +
                    "parsed=${items.size}; totalPages=$totalPages; hasNext=$hasNext; " +
                    "first=${items.take(3).joinToString(" | ") { it.name }}"
            )
            if (items.isEmpty()) {
                VidBoxLogger.stage(
                    "MAIN_PAGE_API_EMPTY",
                    "name=${request.name}; page=$page; code=${response.code}; " +
                        "bytes=${response.text.length}; body=${response.text.take(300)}"
                )
            }

            return newHomePageResponse(request, items, hasNext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VidBoxLogger.stage(
                "MAIN_PAGE_ERROR",
                "name=${request.name}; page=$page; route=${request.data}",
                e
            )
            return newHomePageResponse(request, emptyList(), false)
        }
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


    private fun movieServers(ref: WatchRef): List<EmbedServer> {
        val id = ref.id
        val templates = listOf(
            "Orion" to "https://vidsrc.sh/embed/movie/{id}?autoplay=1",
            "Nova" to "https://vaplayer.ru/embed/movie/{id}?autoplay=true",
            "4K" to "https://embed.vidrift.net/embed/movie/{id}?autoplay=true",
            "Premium" to "https://www.vidy.st/movie/{id}?color=DC2626&autoplay=true",
            "Max" to "https://ythd.org/embed/{id}",
            "Vidpro" to "https://vixsrc.to/movie/{id}",
            "Vidspark" to "https://vidnest.pro/movie/{id}?autoplay=true",
            "Vidfast" to "https://vidfast.vc/movie/{id}?autoplay=true",
            "Nxsha" to "https://nxsha.space/embed/movie/{id}?lang=en&autoplay=true&sub=en",
            "Vidcore" to "https://vidcore.net/movie/{id}?autoPlay=true&sub=en",
            "Rock" to "https://vidrock.net/embed/movie/{id}?autoplay=true",
            "2Embed" to "https://2embed.stream/embed/movie/{id}",
            "Cinemaos" to "https://cinemaos.tech/player/{id}",
            "Prime" to "https://nxsha.space/embed/movie/{id}?lang=en&autoplay=true&one_server=true&server=OrVid-[Multi-Lang]",
            "Netflix" to "https://nxsha.space/embed/movie/{id}?lang=en&autoplay=true&one_server=true&server=ZetPly-[Multi-Lang]",
            "Hotstar" to "https://nxsha.space/embed/movie/{id}?lang=en&autoplay=true&one_server=true&server=QsPly-[Multi-Lang]",
            "Vidnest" to "https://vidnest.fun/movie/{id}",
            "Tongo" to "https://www.nontongo.win/embed/movie/{id}",
            "Echo" to "https://vidlink.pro/movie/{id}?primaryColor=white&secondaryColor=white&iconColor=white&title=false&poster=true&autoplay=true",
            "Mplay" to "https://rozgarlelo.modiplay.xyz/embed/tmdb/movie?id={id}",
            "Bravo" to "https://moviesapi.vip/movie/{id}",
            "Vidking" to "https://www.vidking.net/embed/movie/{id}?autoplay=true",
            "111" to "https://111movies.net/movie/{id}",
            "Jade" to "https://superflixapi.lifestyle/filme/{id}",
            "French" to "https://frembed.uno/embed/movie/{id}",
            "Spanish" to "https://nxsha.space/embed/movie/{id}?lang=es&autoplay=true&sub=es",
            "Hindi" to "https://nxsha.space/embed/movie/{id}?lang=hindi&autoplay=true",
            "Tamil" to "https://nxsha.space/embed/movie/{id}?lang=tamil&autoplay=true",
            "Telugu" to "https://nxsha.space/embed/movie/{id}?lang=telugu&autoplay=true",
            "Arab" to "https://nxsha.space/embed/movie/{id}?lang=ar&autoplay=true&sub=ar",
            "French 2" to "https://nxsha.space/embed/movie/{id}?lang=fr&autoplay=true&sub=fr",
            "Brazil" to "https://nxsha.space/embed/movie/{id}?lang=pt&autoplay=true&sub=pt",
            "Rus" to "https://nxsha.space/embed/movie/{id}?lang=ru&autoplay=true&sub=ru",
            "German" to "https://nxsha.space/embed/movie/{id}?lang=de&autoplay=true&sub=de",
            "Italy" to "https://vixsrc.to/movie/{id}?lang=it",
            "Italy 2" to "https://nxsha.space/embed/movie/{id}?lang=it&autoplay=true&sub=it",
            "Japan" to "https://nxsha.space/embed/movie/{id}?lang=ja&autoplay=true&sub=ja",
            "Polish" to "https://nxsha.space/embed/movie/{id}?lang=pl&autoplay=true&sub=pl",
            "PT" to "https://nxsha.space/embed/movie/{id}?lang=pt&autoplay=true&sub=pt",
            "Thai" to "https://nxsha.space/embed/movie/{id}?lang=th&autoplay=true&sub=th",
            "Turkish" to "https://nxsha.space/embed/movie/{id}?lang=tr&autoplay=true&sub=tr",
            "Rive" to "https://www.rivestream.app/embed?type=movie&id={id}",
            "Flicky" to "https://flicky.host/embed/movie/?id={id}",
            "Peachify" to "https://peachify.top/embed/movie/{id}?autoplay=true&sub=English"
        )
        return templates.map { (name, template) ->
            EmbedServer(name, template.replace("{id}", id))
        }.distinctBy { it.url }
    }

    private fun tvServers(ref: WatchRef): List<EmbedServer> {
        val id = ref.id
        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        val idSeasonEpisode = "$id/$season/$episode"
        val templates = listOf(
            "Orion" to "https://vidsrc.sh/embed/tv/$idSeasonEpisode?autoplay=1",
            "Nova" to "https://vaplayer.ru/embed/tv/$idSeasonEpisode?autoplay=true",
            "4K" to "https://embed.vidrift.net/embed/tv/$idSeasonEpisode?autoplay=true",
            "Premium" to "https://www.vidy.st/tv/$idSeasonEpisode?color=DC2626&nextEpisode=true&episodeSelector=true&autoplayNextEpisode=true&autoplay=true",
            "Vidpro" to "https://vixsrc.to/tv/$idSeasonEpisode",
            "Max" to "https://ythd.org/embed/$id/$season-$episode",
            "Vidspark" to "https://vidnest.pro/tv/$idSeasonEpisode?autoplay=true",
            "Vidfast" to "https://vidfast.vc/tv/$idSeasonEpisode?autoplay=true",
            "Nxsha" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=en&autoplay=true&sub=en",
            "Vidcore" to "https://vidcore.net/tv/$idSeasonEpisode?autoPlay=true&sub=en",
            "Rock" to "https://vidrock.net/embed/tv/$idSeasonEpisode?autoplay=true&nextbutton=false&episodeselector=false",
            "Primesrc" to "https://primesrc.me/embed/tv?tmdb=$id&season=$season&episode=$episode",
            "2Embed" to "https://www.2embed.stream/embed/tv/$idSeasonEpisode",
            "Cinemaos" to "https://cinemaos.tech/player/$idSeasonEpisode",
            "Prime" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=en&autoplay=true&one_server=true&server=OrVid-[Multi-Lang]",
            "Netflix" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=en&autoplay=true&one_server=true&server=ZetPly-[Multi-Lang]",
            "Hotstar" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=en&autoplay=true&one_server=true&server=QsPly-[Multi-Lang]",
            "Vidnest" to "https://vidnest.fun/tv/$idSeasonEpisode",
            "Tongo" to "https://www.nontongo.win/embed/tv/$idSeasonEpisode",
            "Echo" to "https://vidlink.pro/tv/$idSeasonEpisode?primaryColor=white&secondaryColor=white&iconColor=white&title=false&poster=true&autoplay=true",
            "Mplay" to "https://rozgarlelo.modiplay.xyz/embed/tmdb/tv?id=$id&s=$season&e=$episode",
            "Xpass" to "https://play.xpass.top/e/tv/$idSeasonEpisode",
            "Bravo" to "https://moviesapi.vip/tv/$idSeasonEpisode",
            "Vidking" to "https://www.vidking.net/embed/tv/$idSeasonEpisode?autoplay=true&episodeSelector=true",
            "111" to "https://111movies.net/tv/$idSeasonEpisode",
            "Jade" to "https://superflixapi.lifestyle/serie/$idSeasonEpisode",
            "French" to "https://frembed.uno/embed/serie/$id?sa=$season&epi=$episode",
            "Spanish" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=es&autoplay=true&sub=es",
            "Hindi" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=hindi&autoplay=true",
            "Tamil" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=tamil&autoplay=true",
            "Telugu" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=telugu&autoplay=true",
            "Arab" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=ar&autoplay=true&sub=ar",
            "French 2" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=fr&autoplay=true&sub=fr",
            "Brazil" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=pt&autoplay=true&sub=pt",
            "Rus" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=ru&autoplay=true&sub=ru",
            "German" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=de&autoplay=true&sub=de",
            "Italy" to "https://vixsrc.to/tv/$idSeasonEpisode?lang=it",
            "Italy 2" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=it&autoplay=true&sub=it",
            "Japan" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=ja&autoplay=true&sub=ja",
            "Polish" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=pl&autoplay=true&sub=pl",
            "PT" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=pt&autoplay=true&sub=pt",
            "Thai" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=th&autoplay=true&sub=th",
            "Turkish" to "https://nxsha.space/embed/tv/$idSeasonEpisode?lang=tr&autoplay=true&sub=tr",
            "Rive" to "https://www.rivestream.app/embed?type=tv&id=$id&season=$season&episode=$episode",
            "Flicky" to "https://flicky.host/embed/tv/?id=$id/$season/$episode",
            "Peachify" to "https://peachify.top/embed/tv/$idSeasonEpisode?autoplay=true&sub=English"
        )
        return templates.map { (name, url) -> EmbedServer(name, url) }
            .distinctBy { it.url }
    }

    private fun animeServers(ref: WatchRef): List<EmbedServer> {
        val id = ref.id
        val episode = ref.episode ?: 1
        return listOf(
            EmbedServer("AniSrc SUB", "https://anisrc.ru/embed/anime/$id/$episode-sub?autoplay=1&autonext=0"),
            EmbedServer("AniSrc DUB", "https://anisrc.ru/embed/anime/$id/$episode-dub?autoplay=1&autonext=0")
        )
    }

    private fun serversFor(ref: WatchRef): List<EmbedServer> {
        return when (ref.kind) {
            "movie" -> movieServers(ref)
            "tv" -> tvServers(ref)
            "anime" -> animeServers(ref)
            else -> emptyList()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ref = parseWatchRef(data)
        VidBoxLogger.stage("LOAD_LINKS", "START data=$data")

        if (ref == null) {
            VidBoxLogger.stage("ERROR", "Không phân tích được watch data: $data")
            VidBoxLogger.copyToClipboard("VidBox: watch data không hợp lệ")
            return false
        }

        val watchUrl = watchData(
            ref.kind,
            ref.id,
            ref.season ?: 1,
            ref.episode ?: 1
        )
        val mediaData = if (ref.kind == "tv") {
            mainUrl + "/tv/" + ref.id + "/" + (ref.season ?: 1) + "/" + (ref.episode ?: 1)
        } else {
            mainUrl + "/" + ref.kind + "/" + ref.id
        }

        val seenLinks = Collections.synchronizedSet(mutableSetOf<String>())
        val seenSubtitles = Collections.synchronizedSet(mutableSetOf<String>())
        val linkCount = AtomicInteger(0)
        val subtitleCount = AtomicInteger(0)

        val safeLink: (ExtractorLink) -> Unit = { link ->
            val isNew = synchronized(seenLinks) { seenLinks.add(link.url) }
            if (isNew) {
                synchronized(callback) { callback.invoke(link) }
                linkCount.incrementAndGet()
                VidBoxLogger.stage("LINK", "FOUND ${link.name} | ${link.url.take(220)}")
            }
        }
        val safeSubtitle: (SubtitleFile) -> Unit = { subtitle ->
            val isNew = synchronized(seenSubtitles) { seenSubtitles.add(subtitle.url) }
            if (isNew) {
                synchronized(subtitleCallback) { subtitleCallback.invoke(subtitle) }
                subtitleCount.incrementAndGet()
                VidBoxLogger.stage("SUBTITLE", "FOUND ${subtitle.lang} | ${subtitle.url.take(180)}")
            }
        }

        try {
            VidBoxLogger.stage(
                "LOAD_LINKS",
                "Media=${ref.kind}/${ref.id} S${ref.season ?: 1}E${ref.episode ?: 1}; resolve VidRift 4K"
            )

            // VidBox's 4K button points to embed.vidrift.net. This host requires
            // the dedicated VidRift API/WebView extractor for signed source metadata.
            if (ref.kind == "movie" || ref.kind == "tv") {
                val vidRiftResult = try {
                    withTimeoutOrNull(26_000L) {
                        VidRiftExtractor().invoke(mediaData, safeSubtitle, safeLink)
                    } ?: false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VidBoxLogger.stage("ERROR", "VidRift extractor lỗi: ${e.message}", e)
                    false
                }
                VidBoxLogger.stage(
                    "VIDRIFT",
                    "result=$vidRiftResult links=${linkCount.get()} subs=${subtitleCount.get()}"
                )
            }

            // Prime/Netflix/Hotstar and language variants use nxsha.space. The
            // site has a dynamic /api/servers + /api/sources flow, not simple iframes.
            if (linkCount.get() == 0 && (ref.kind == "movie" || ref.kind == "tv")) {
                VidBoxLogger.stage("LOAD_LINKS", "VidRift chưa có link; thử Nxsha API")
                val nxshaResult = try {
                    withTimeoutOrNull(30_000L) {
                        NxshaExtractor().invoke(mediaData, safeSubtitle, safeLink)
                    } ?: false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VidBoxLogger.stage("ERROR", "Nxsha extractor lỗi: ${e.message}", e)
                    false
                }
                VidBoxLogger.stage(
                    "NXSHA",
                    "result=$nxshaResult links=${linkCount.get()} subs=${subtitleCount.get()}"
                )
            }

            // Use standard CloudStream extractors only for the remaining public
            // VidBox servers. Language aliases are covered by NxshaExtractor above.
            if (linkCount.get() == 0) {
                val preferred = setOf(
                    "Orion", "Nova", "Premium", "Max", "Vidspark",
                    "Vidfast", "Vidcore", "Rock", "2Embed", "Cinemaos",
                    "Vidnest", "Tongo", "Echo", "Vidking", "111",
                    "Bravo", "Peachify", "Flicky", "Rive"
                )
                val fallbackServers = serversFor(ref)
                    .filter { it.name in preferred }
                    .distinctBy { it.url }
                VidBoxLogger.stage("LOAD_LINKS", "Thử ${fallbackServers.size} server extractor chuẩn")

                val semaphore = Semaphore(permits = 3)
                coroutineScope {
                    fallbackServers.map { server ->
                        async {
                            semaphore.withPermit {
                                val before = linkCount.get()
                                val resolved = try {
                                    withTimeoutOrNull(7_000L) {
                                        loadExtractor(server.url, watchUrl, safeSubtitle, safeLink)
                                    } ?: false
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    VidBoxLogger.stage("SERVER_ERROR", "${server.name}: ${e.message}", e)
                                    false
                                }
                                VidBoxLogger.stage(
                                    "SERVER",
                                    "${server.name}: resolved=$resolved newLinks=${linkCount.get() - before}"
                                )
                            }
                        }
                    }.awaitAll()
                }
            }

            if (linkCount.get() > 0 && !ref.title.isNullOrBlank()) {
                try {
                    withTimeoutOrNull(8_000L) {
                        VidBoxSubtitleCat.fetch(
                            title = ref.title,
                            year = ref.year,
                            season = ref.season,
                            episode = ref.episode,
                            subtitleCallback = safeSubtitle
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VidBoxLogger.stage("SUBTITLE_ERROR", "SubtitleCat: ${e.message}", e)
                }
            }

            val success = linkCount.get() > 0
            VidBoxLogger.stage(
                if (success) "LOAD_LINKS" else "ERROR",
                "END success=$success links=${linkCount.get()} subtitles=${subtitleCount.get()} media=$mediaData"
            )
            return success
        } catch (e: CancellationException) {
            VidBoxLogger.stage("ERROR", "loadLinks cancelled: ${e.message}", e)
            throw e
        } catch (e: Exception) {
            VidBoxLogger.stage("ERROR", "loadLinks lỗi: ${e.message}", e)
            return linkCount.get() > 0
        } finally {
            // One clipboard copy per playback attempt; no repeated TV popups.
            VidBoxLogger.copyToClipboard(
                if (linkCount.get() > 0) "VidBox LoadLinks: ${linkCount.get()} link"
                else "VidBox LoadLinks: không tìm thấy link"
            )
        }
    }
}
