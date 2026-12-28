package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import java.net.URLEncoder

class WatchaProvider : MainAPI() {

    override var mainUrl = WatchaConfig.SITE
    override var name = "Watcha"
    override var lang = "en"
    override val hasMainPage = true
    override val usesWebView = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "trending/all/day" to "Trending",
        "movie/popular" to "Popular Movies",
        "movie/top_rated" to "Top Rated Movies",
        "tv/popular" to "Popular TV Shows",
        "tv/top_rated" to "Top Rated TV Shows",
        "discover/movie?with_genres=28&sort_by=popularity.desc" to "Action",
        "discover/movie?with_genres=35&sort_by=popularity.desc" to "Comedy",
        "discover/movie?with_genres=878&sort_by=popularity.desc" to "Sci-Fi",
        "discover/movie?with_genres=27&sort_by=popularity.desc" to "Horror",
        "discover/movie?with_genres=80&sort_by=popularity.desc" to "Crime"
    )

    private fun tmdbUrl(path: String, extra: String = ""): String {
        val sep = if (path.contains("?")) "&" else "?"
        return "${WatchaConfig.TMDB_API}/$path${sep}api_key=${WatchaConfig.TMDB_KEY}&language=${WatchaConfig.TMDB_LANG}$extra"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val res = app.get(tmdbUrl(request.data, "&page=$page"), timeout = 15L).parsed<TmdbPage>()
            val forcedType = when {
                request.data.startsWith("movie") || request.data.startsWith("discover/movie") -> "movie"
                request.data.startsWith("tv") || request.data.startsWith("discover/tv") -> "tv"
                else -> null
            }
            val items = res.results.orEmpty().mapNotNull { it.toSearchResponse(forcedType) }
            val hasNext = page < (res.totalPages ?: 1)
            newHomePageResponse(request.name, items, hasNext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Watcha: getMainPage(${request.name}, p=$page) error: ${e.message}")
            newHomePageResponse(request.name, emptyList(), false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        return try {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val res = app.get(tmdbUrl("search/multi", "&query=$encoded&include_adult=false"), timeout = 15L)
                .parsed<TmdbPage>()
            res.results.orEmpty()
                .filter { it.mediaType == "movie" || it.mediaType == "tv" }
                .mapNotNull { it.toSearchResponse(null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Watcha: search($q) error: ${e.message}")
            emptyList()
        }
    }

    private fun TmdbItem.toSearchResponse(forcedType: String?): SearchResponse? {
        val tmdbId = id ?: return null
        val kind = mediaType ?: forcedType ?: return null
        val displayTitle = (title ?: name)?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val poster = posterPath?.takeIf { it.isNotBlank() }?.let { "${WatchaConfig.TMDB_IMG_W500}$it" }
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

        return when (kind) {
            "tv" -> newTvSeriesSearchResponse(displayTitle, "$mainUrl/tv/$tmdbId", TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            "movie" -> newMovieSearchResponse(displayTitle, "$mainUrl/movie/$tmdbId", TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
            else -> null
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val target = WatchaConfig.parseTarget(url) ?: return null
            val kind = if (target.isTv) "tv" else "movie"
            val details = app.get(
                tmdbUrl("$kind/${target.id}", "&append_to_response=recommendations"),
                timeout = 15L
            ).parsed<TmdbDetails>()

            val title = (details.title ?: details.name)?.trim()?.takeIf { it.isNotBlank() } ?: return null
            val poster = details.posterPath?.takeIf { it.isNotBlank() }?.let { "${WatchaConfig.TMDB_IMG_W500}$it" }
            val backdrop = details.backdropPath?.takeIf { it.isNotBlank() }?.let { "${WatchaConfig.TMDB_IMG_W1280}$it" }
            val plot = details.overview?.takeIf { it.isNotBlank() }
            val year = (details.releaseDate ?: details.firstAirDate)?.take(4)?.toIntOrNull()
            val tags = details.genres.orEmpty().mapNotNull { it.name?.takeIf(String::isNotBlank) }
            val recs = details.recommendations?.results.orEmpty()
                .mapNotNull { it.toSearchResponse(kind) }
                .take(15)

            if (target.isTv) {
                val episodes = mutableListOf<Episode>()
                details.seasons.orEmpty()
                    .filter { (it.seasonNumber ?: 0) > 0 }
                    .sortedBy { it.seasonNumber ?: 0 }
                    .forEach { s ->
                        val sn = s.seasonNumber ?: return@forEach
                        val count = (s.episodeCount ?: 0).coerceAtMost(500)
                        for (epNum in 1..count) {
                            episodes.add(
                                newEpisode("$mainUrl/tv/${target.id}/$sn/$epNum") {
                                    this.name = "Episode $epNum"
                                    this.season = sn
                                    this.episode = epNum
                                }
                            )
                        }
                    }

                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                    this.tags = tags
                    this.recommendations = recs
                }
            } else {
                newMovieLoadResponse(title, url, TvType.Movie, "$mainUrl/movie/${target.id}") {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                    this.tags = tags
                    this.recommendations = recs
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Watcha: load($url) error: ${e.message}")
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            WatchaExtractor().invoke(data, subtitleCallback, callback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Watcha: loadLinks($data) error: ${e.message}")
            false
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbPage(
        val results: List<TmdbItem>? = null,
        @JsonProperty("total_pages") val totalPages: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbItem(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        @JsonProperty("media_type") val mediaType: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbGenre(val name: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbSeason(
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("episode_count") val episodeCount: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbDetails(
        val title: String? = null,
        val name: String? = null,
        val overview: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        val genres: List<TmdbGenre>? = null,
        val seasons: List<TmdbSeason>? = null,
        val recommendations: TmdbPage? = null
    )
}
