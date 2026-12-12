package com.lagradost

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder

/**
 * EmbedMaster is a player/embed service, not a public catalogue website.
 * Use the repository's TMDB proxy for discovery and metadata, then send
 * the selected TMDB ID to EmbedMaster's documented movie/TV embed URL.
 */
class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbApi = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private val tmdbKey = "c3d997893bf55c01f39f821b53781547"
    private val userAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private fun tmdbHeaders() = mapOf("User-Agent" to userAgent)

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/movie/week?api_key=$tmdbKey" to "Phim thịnh hành",
        "$tmdbApi/trending/tv/week?api_key=$tmdbKey" to "Phim bộ thịnh hành",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Phim lẻ phổ biến",
        "$tmdbApi/tv/popular?api_key=$tmdbKey" to "Phim bộ phổ biến"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val pageUrl = if (page > 1) {
            val separator = if (request.data.contains("?")) "&" else "?"
            request.data + separator + "page=" + page
        } else {
            request.data
        }

        val response = runCatching {
            app.get(pageUrl, headers = tmdbHeaders()).parsedSafe<TmdbPage>()
        }.getOrNull()

        val items = response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
        val hasNext = (response?.totalPages ?: 1) > page

        // Always return a valid page object. A temporary API/network failure
        // should show an empty category, not leave the provider view unrendered.
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()

        val searchUrl = "$tmdbApi/search/multi?api_key=$tmdbKey&query=" +
            URLEncoder.encode(query.trim(), "UTF-8")

        val response = runCatching {
            app.get(searchUrl, headers = tmdbHeaders()).parsedSafe<TmdbPage>()
        }.getOrNull()

        return response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    private fun TmdbItem.toSearchResponse(): SearchResponse? {
        val tmdbId = id ?: return null
        val isTv = when (mediaType) {
            "tv" -> true
            "movie" -> false
            else -> name != null && title == null
        }
        // The multi-search endpoint also returns people; ignore them.
        if (mediaType == "person") return null

        val displayTitle = if (isTv) name ?: title else title ?: name
        if (displayTitle.isNullOrBlank()) return null

        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

        return if (isTv) {
            newTvSeriesSearchResponse(
                displayTitle,
                "$mainUrl/tv/$tmdbId",
                TvType.TvSeries
            ) {
                posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(
                displayTitle,
                "$mainUrl/movie/$tmdbId",
                TvType.Movie
            ) {
                posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val match = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
            .find(url) ?: return null

        val type = match.groupValues[1]
        val tmdbId = match.groupValues[2]
        val isTv = type == "tv"
        val requestedSeason = match.groupValues.getOrNull(3)?.toIntOrNull() ?: 1

        val details = runCatching {
            app.get(
                "$tmdbApi/$type/$tmdbId?api_key=$tmdbKey",
                headers = tmdbHeaders()
            ).parsedSafe<TmdbDetails>()
        }.getOrNull()

        val displayTitle = details?.title ?: details?.name ?: "EmbedMaster"
        val poster = details?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val year = (details?.releaseDate ?: details?.firstAirDate)?.take(4)?.toIntOrNull()
        val plot = details?.overview

        if (!isTv) {
            return newMovieLoadResponse(
                displayTitle,
                url,
                TvType.Movie,
                "embedmaster:movie:$tmdbId"
            ) {
                posterUrl = poster
                this.year = year
                this.plot = plot
            }
        }

        // Load the selected season (season 1 by default) so each episode
        // carries the exact URL expected by EmbedMaster.
        val season = runCatching {
            app.get(
                "$tmdbApi/tv/$tmdbId/season/$requestedSeason?api_key=$tmdbKey",
                headers = tmdbHeaders()
            ).parsedSafe<TmdbSeason>()
        }.getOrNull()

        val episodes = season?.episodes.orEmpty().mapNotNull { episode ->
            val episodeNumber = episode.episodeNumber ?: return@mapNotNull null
            newEpisode("embedmaster:tv:$tmdbId:$requestedSeason:$episodeNumber") {
                this.name = episode.name?.takeIf { it.isNotBlank() } ?: "Tập $episodeNumber"
                this.season = requestedSeason
                this.episode = episodeNumber
                this.description = episode.overview
            }
        }

        return newTvSeriesLoadResponse(
            displayTitle,
            url,
            TvType.TvSeries,
            episodes
        ) {
            posterUrl = poster
            this.year = year
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return EmbedMasterExtractor().invoke(data, subtitleCallback, callback)
    }

    private data class TmdbPage(
        val results: List<TmdbItem>?,
        @JsonProperty("total_pages") val totalPages: Int?
    )

    private data class TmdbItem(
        val id: Int?,
        val title: String?,
        val name: String?,
        @JsonProperty("media_type") val mediaType: String?,
        @JsonProperty("poster_path") val posterPath: String?,
        @JsonProperty("release_date") val releaseDate: String?,
        @JsonProperty("first_air_date") val firstAirDate: String?
    )

    private data class TmdbDetails(
        val title: String?,
        val name: String?,
        val overview: String?,
        @JsonProperty("poster_path") val posterPath: String?,
        @JsonProperty("release_date") val releaseDate: String?,
        @JsonProperty("first_air_date") val firstAirDate: String?
    )

    private data class TmdbSeason(
        val episodes: List<TmdbEpisode>?
    )

    private data class TmdbEpisode(
        @JsonProperty("episode_number") val episodeNumber: Int?,
        val name: String?,
        val overview: String?
    )
}
