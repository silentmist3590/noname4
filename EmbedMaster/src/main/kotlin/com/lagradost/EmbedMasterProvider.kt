package com.lagradost

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder

class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbApi = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private val tmdbKey = "c3d997893bf55c01f39f821b53781547"
    private val userAgent = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    private fun tmdbHeaders() = mapOf("User-Agent" to userAgent)

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/movie/week?api_key=$tmdbKey" to "Phim thịnh hành",
        "$tmdbApi/trending/tv/week?api_key=$tmdbKey" to "Phim bộ thịnh hành",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Phim lẻ phổ biến",
        "$tmdbApi/tv/popular?api_key=$tmdbKey" to "Phim bộ phổ biến"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page > 1) {
            val sep = if (request.data.contains("?")) "&" else "?"
            "$request.data$sep page=$page".replace(" ", "")
        } else {
            request.data
        }

        val response = runCatching {
            app.get(pageUrl, headers = tmdbHeaders()).parsedSafe<TmdbPage>()
        }.getOrNull()

        val items = response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
        val hasNext = (response?.totalPages ?: 1) > page

        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()

        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = "$tmdbApi/search/multi?api_key=$tmdbKey&query=$encoded"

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

        if (mediaType == "person") return null

        val displayTitle = if (isTv) name ?: title else title ?: name
        if (displayTitle.isNullOrBlank()) return null

        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

        return if (isTv) {
            newTvSeriesSearchResponse(
                displayTitle,
                "embedmaster:tv:$tmdbId:1:1",
                TvType.TvSeries
            ) {
                posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(
                displayTitle,
                "embedmaster:movie:$tmdbId",
                TvType.Movie
            ) {
                posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfterLast(":")
        val isTv = url.startsWith("embedmaster:tv:")
        val type = if (isTv) "tv" else "movie"

        val details = runCatching {
            app.get(
                "$tmdbApi/$type/$id?api_key=$tmdbKey",
                headers = tmdbHeaders()
            ).parsedSafe<TmdbDetails>()
        }.getOrNull() ?: return null

        val displayTitle = details.title ?: details.name ?: "EmbedMaster"
        val poster = details.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val plot = details.overview

        return if (!isTv) {
            newMovieLoadResponse(
                displayTitle,
                url,
                TvType.Movie,
                "embedmaster:movie:$id"
            ) {
                posterUrl = poster
                this.year = (details.releaseDate ?: details.firstAirDate)?.take(4)?.toIntOrNull()
                this.plot = plot
            }
        } else {
            newTvSeriesLoadResponse(
                displayTitle,
                url,
                TvType.TvSeries,
                listOf(newEpisode("embedmaster:tv:$id:1:1") {
                    this.name = "Tập 1"
                    this.season = 1
                    this.episode = 1
                })
            ) {
                posterUrl = poster
                this.year = (details.releaseDate ?: details.firstAirDate)?.take(4)?.toIntOrNull()
                this.plot = plot
            }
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
