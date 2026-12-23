package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.net.URLEncoder

/**
 * Provider chính theo đúng mẫu NxshaProvider.kt của repo silentmist3590/noname4:
 * - Tương thích CloudStream 4.5.2, Android TV 7 (1GB RAM).
 * - 9 hàng TMDB phân trang tự động (rethrow CancellationException đúng chuẩn coroutine).
 * - Hỗ trợ NiceHttp / OkHttp safeClient TLS 1.2 + Proxy chống đổi đuôi.
 */
class NhdApiProvider : MainAPI() {
    override var mainUrl: String
        get() = PluginPrefs.baseUrl
        set(value) { PluginPrefs.baseUrl = value }

    override var name = "NhdApi"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Others)

    private val imgBase = "https://image.tmdb.org/t/p/w342" // Nhẹ RAM hơn w500 trên TV 1GB RAM
    private val mapper = jacksonObjectMapper()
    private val reqSemaphore = Semaphore(NhdApiConfig.API_CONCURRENCY)

    override val mainPage = mainPageOf(
        "movie/popular" to "Video phổ biến",
        "movie/top_rated" to "Top Rating",
        "tv/popular" to "TV Series",
        "discover/movie?with_genres=35&sort_by=popularity.desc" to "Hài",
        "discover/movie?with_genres=28&sort_by=popularity.desc" to "Hành động",
        "discover/movie?with_genres=10752&sort_by=popularity.desc" to "Chiến tranh",
        "discover/movie?with_genres=36&sort_by=popularity.desc" to "Cổ trang",
        "discover/movie?with_keywords=445&without_keywords=6443&include_adult=true&sort_by=popularity.desc" to "Pornography",
        "discover/movie?with_keywords=256466&without_keywords=6443&include_adult=true&sort_by=popularity.desc" to "Erotic"
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbPage(
        val results: List<TmdbItem>? = null,
        @JsonProperty("total_pages") val totalPages: Int? = 1
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbItem(
        val id: Int? = null,
        @JsonProperty("media_type") val mediaType: String? = null,
        val title: String? = null,
        val name: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null
    )

    private fun tmdbUrl(path: String, extra: String = ""): String {
        val clean = path.trimStart('/')
        val sep = if (clean.contains("?")) "&" else "?"
        val keyPart = if (PluginPrefs.tmdbReadToken.isBlank() && PluginPrefs.tmdbApiKey.isNotBlank()) {
            "api_key=${URLEncoder.encode(PluginPrefs.tmdbApiKey, "UTF-8")}&"
        } else ""
        return "${PluginPrefs.tmdbApiBase}/$clean${sep}${keyPart}language=${NhdApiConfig.TMDB_LANG}$extra"
    }

    private suspend fun tmdbGet(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val rb = Request.Builder().url(url)
                .header("User-Agent", CloudflareHelper.defaultUserAgent)
                .header("Accept", "application/json")
            if (PluginPrefs.tmdbReadToken.isNotBlank()) {
                rb.header("Authorization", "Bearer ${PluginPrefs.tmdbReadToken}")
            }
            CloudflareHelper.safeClient.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    NhdApiLogger.e("TMDB", "HTTP ${resp.code} url=$url")
                    return@withContext null
                }
                resp.body?.string()
            }
        }.onFailure { NhdApiLogger.e("TMDB", "Exception url=$url", it) }.getOrNull()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        try {
            val raw = reqSemaphore.withPermit { tmdbGet(tmdbUrl(request.data, "&page=$page")) }
                ?: return newHomePageResponse(request.name, emptyList(), false)
            val res = mapper.readValue(raw, TmdbPage::class.java)
            val forced = when {
                request.data.startsWith("movie") || request.data.startsWith("discover/movie") -> "movie"
                request.data.startsWith("tv") || request.data.startsWith("discover/tv") -> "tv"
                else -> null
            }
            val items = res.results.orEmpty().mapNotNull { it.toSearch(forced) }
            val hasNext = page < minOf(res.totalPages ?: 1, 500)
            NhdApiLogger.stage("LOAD_HOME", "Row='${request.name}' page=$page items=${items.size} hasNext=$hasNext")
            return newHomePageResponse(request.name, items, hasNext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NhdApiLogger.reportError("Main", "Tải danh mục ${request.name} trang $page thất bại", e)
            throw e
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        return try {
            val q = URLEncoder.encode(trimmed, "UTF-8")
            val raw = reqSemaphore.withPermit { tmdbGet(tmdbUrl("search/multi", "&query=$q&include_adult=true")) }
                ?: return emptyList()
            val res = runCatching { mapper.readValue(raw, TmdbPage::class.java) }.getOrNull() ?: return emptyList()
            val items = res.results.orEmpty()
                .filter { it.mediaType == "movie" || it.mediaType == "tv" }
                .mapNotNull { it.toSearch(null) }
            NhdApiLogger.stage("LOAD_HOME", "Search='$trimmed' items=${items.size}")
            items
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NhdApiLogger.reportError("Search", "Tìm kiếm '$trimmed' thất bại", e)
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    private fun TmdbItem.toSearch(forced: String?): SearchResponse? {
        val tmdbId = id ?: return null
        val kind = mediaType ?: forced ?: return null
        val t = title ?: name ?: return null
        val poster = posterPath?.let { "$imgBase$it" }
        return when (kind) {
            "tv" -> newTvSeriesSearchResponse(t, "${PluginPrefs.baseUrl}/tv/$tmdbId", TvType.TvSeries) { posterUrl = poster }
            "movie" -> newMovieSearchResponse(t, "${PluginPrefs.baseUrl}/movie/$tmdbId", TvType.Movie) { posterUrl = poster }
            else -> null
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        try {
            val target = NhdApiConfig.parseTarget(url)
            if (target == null) {
                NhdApiLogger.reportError("Load", "Không nhận diện được URL phim: $url")
                return null
            }
            val kind = if (target.isTv) "tv" else "movie"
            val raw = reqSemaphore.withPermit {
                tmdbGet(tmdbUrl("$kind/${target.id}", "&append_to_response=external_ids"))
                    ?: tmdbGet(tmdbUrl("$kind/${target.id}"))
            }
            if (raw.isNullOrBlank()) {
                NhdApiLogger.reportError("Load", "TMDB không trả dữ liệu cho $kind/${target.id} (base=${PluginPrefs.tmdbApiBase})")
                return null
            }

            val root = mapper.readTree(raw)
            val title = root.path("title").asText("").ifBlank { root.path("name").asText("TMDB #${target.id}") }
            val plot = root.path("overview").asText("")
            val poster = root.path("poster_path").asText("").takeIf { it.isNotBlank() }?.let { "$imgBase$it" }
            val backdrop = root.path("backdrop_path").asText("").takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w780$it" }
            val year = root.path("release_date").asText("").ifBlank { root.path("first_air_date").asText("") }.take(4).toIntOrNull()
            val imdbId = root.path("external_ids").path("imdb_id").asText("").takeIf { it.startsWith("tt") }

            NhdApiLogger.stage("LOAD_VIDEO", "type=$kind tmdb=${target.id} imdb=$imdbId title=$title")

            if (target.isTv) {
                val episodes = ArrayList<Episode>()
                val seasons = root.path("seasons")
                if (seasons.isArray) {
                    for (sNode in seasons) {
                        val sNum = sNode.path("season_number").asInt(0)
                        val epCount = sNode.path("episode_count").asInt(0)
                        if (sNum <= 0 || epCount <= 0) continue
                        for (eNum in 1..minOf(epCount, 200)) {
                            val epData = "tv:${target.id}:$sNum:$eNum|${imdbId.orEmpty()}"
                            episodes.add(newEpisode(epData) {
                                this.name = "Tập $eNum"
                                this.season = sNum
                                this.episode = eNum
                            })
                        }
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                    if (!imdbId.isNullOrBlank()) addImdbId(imdbId)
                }
            }

            return newMovieLoadResponse(title, url, TvType.Movie, "movie:${target.id}|${imdbId.orEmpty()}") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                if (!imdbId.isNullOrBlank()) addImdbId(imdbId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NhdApiLogger.reportError("Load", "Lỗi tải chi tiết $url", e)
            return null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        val target = NhdApiConfig.parseTarget(parts[0]) ?: return false
        val imdbId = parts.getOrNull(1)?.takeIf { it.startsWith("tt") }
        val base = PluginPrefs.baseUrl

        val candidates = listOf(
            "NHD Play - Main" to NhdApiConfig.embedUrl(target.id, target.isTv, target.season, target.episode),
            "NHD Play - Query Mirror" to NhdApiConfig.queryFallbackUrl(target.id, target.isTv, target.season, target.episode)
        )

        val collectedServerSubs = java.util.Collections.synchronizedList(ArrayList<SubtitleFile>())
        val seenSubUrls = HashSet<String>()
        val subLock = Any()
        fun emitSubSafe(sf: SubtitleFile) {
            try {
                val key = sf.url.lowercase()
                val shouldEmit = synchronized(subLock) { seenSubUrls.add(key) }
                if (shouldEmit) {
                    NhdApiLogger.stage("SUBTITLE", "Emit ${sf.lang} -> ${sf.url}")
                    subtitleCallback(sf)
                }
            } catch (t: Throwable) {
                NhdApiLogger.stage("SUBTITLE", "emitSubSafe lỗi", t)
            }
        }

        var foundAny = false
        val extractor = NhdApiExtractor()

        // 1) Tải song song TẤT CẢ nguồn phụ đề (cancellable OkHttp, tối đa 5s, dùng SubtitleFile trực tiếp tránh NoSuchMethodError)
        NhdApiLogger.stage("SUBTITLE", "Bắt đầu tải phụ đề (tmdb=${target.id} imdb=${imdbId ?: "NONE"} isTv=${target.isTv})")
        val preSubQueue = java.util.Collections.synchronizedList(ArrayList<SubtitleFile>())
        try {
            NhdApiSubtitles.loadBestSubtitles(
                tmdbId = target.id,
                imdbId = imdbId,
                season = target.season,
                episode = target.episode,
                serverSubs = emptyList(),
                nhdPlayerSubs = emptyList(),
                emitImmediate = { preSubQueue.add(it) },
                subtitleCallback = { preSubQueue.add(it) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NhdApiLogger.stage("SUBTITLE", "loadBestSubtitles lỗi (bỏ qua để vẫn load video)", t)
        }
        synchronized(preSubQueue) { ArrayList(preSubQueue) }.forEach { emitSubSafe(it) }
        if (preSubQueue.isEmpty()) {
            NhdApiLogger.stage("SUBTITLE", "CẢNH BÁO: không thu được phụ đề nào trong 5s (imdb=${imdbId ?: "NONE"})")
        }

        // 2) Tải luồng video SSE (giới hạn 30s)
        val sseResult = try {
            extractor.resolveViaSseStream(
                tmdbId = target.id,
                isTv = target.isTv,
                season = target.season,
                episode = target.episode,
                subtitleCallback = { collectedServerSubs.add(it) }
            ) { link ->
                foundAny = true
                callback(link)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NhdApiLogger.stage("ERROR", "resolveViaSseStream lỗi", t)
            NhdApiExtractor.SseResult(false, false)
        }

        // 3) Chỉ fallback quét HTML/iframe tĩnh khi không phải lỗi thiếu API key và chưa tìm thấy link
        if (!foundAny && !sseResult.apiKeyRequired) {
            for ((label, targetUrl) in candidates) {
                try {
                    val (code, html) = CloudflareHelper.getWithBypass(NhdApiExtractor.appContext, targetUrl, "$base/")
                    NhdApiLogger.stage("LOAD_LINK", "$label HTTP $code len=${html.length}")

                    if (html.isNotBlank()) {
                        Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                            .findAll(html).map { it.groupValues[1] }.filter { it.startsWith("http") }.distinct()
                            .forEachIndexed { i, iframeUrl ->
                                loadExtractor(iframeUrl, "$base/", { collectedServerSubs.add(it) }) { link ->
                                    foundAny = true
                                    callback(link)
                                }
                                NhdApiLogger.stage("LOAD_LINK", "Iframe #${i + 1} -> $iframeUrl")
                            }

                        extractor.getUrl(targetUrl, "$base/", { collectedServerSubs.add(it) }) { link ->
                            foundAny = true
                            callback(link)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    NhdApiLogger.stage("ERROR", "loadLinks lỗi tại $label", e)
                }
            }
        }

        // 4) Emit thêm phụ đề server phát hiện từ SSE meta / iframe (nếu có)
        synchronized(collectedServerSubs) { ArrayList(collectedServerSubs) }.take(6).forEach { s ->
            val fixed = NhdApiSubtitles.appendSubExtFragment(s.url, "srt")
            if (fixed.startsWith("http")) {
                emitSubSafe(NhdApiSubtitles.makeSubtitleFile(s.lang, fixed))
            }
        }
        return foundAny
    }
}
