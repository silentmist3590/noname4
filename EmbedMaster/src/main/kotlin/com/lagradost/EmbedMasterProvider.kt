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

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/movie/week?api_key=$tmdbKey" to "Phim thịnh hành",
        "$tmdbApi/trending/tv/week?api_key=$tmdbKey" to "Phim bộ thịnh hành",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Phim lẻ phổ biến"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page > 1) "${request.data}${if (request.data.contains("?")) "&" else "?"}page=$page" else request.data
        val response = runCatching { app.get(pageUrl, headers = mapOf("User-Agent" to userAgent)).parsedSafe<TmdbPage>() }.getOrNull()
        return newHomePageResponse(request.name, response?.results.orEmpty().mapNotNull { it.toSearchResponse() }, hasNext = (response?.totalPages ?: 1) > page)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = "$tmdbApi/search/multi?api_key=$tmdbKey&query=$encoded"
        val response = runCatching { app.get(searchUrl, headers = mapOf("User-Agent" to userAgent)).parsedSafe<TmdbPage>() }.getOrNull()
        return response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    private fun TmdbItem.toSearchResponse(): SearchResponse? {
        val tmdbId = id ?: return null
        val isTv = (mediaType == "tv" || (name != null && title == null))
        val displayTitle = if (isTv) name ?: title else title ?: name
        if (displayTitle.isNullOrBlank()) return null
        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        return if (isTv) newTvSeriesSearchResponse(displayTitle, "embedmaster:tv:$tmdbId", TvType.TvSeries) { posterUrl = poster }
        else newMovieSearchResponse(displayTitle, "embedmaster:movie:$tmdbId", TvType.Movie) { posterUrl = poster }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfterLast(":")
        val isTv = url.startsWith("embedmaster:tv:")
        val type = if (isTv) "tv" else "movie"
        val details = runCatching { app.get("$tmdbApi/$type/$id?api_key=$tmdbKey", headers = mapOf("User-Agent" to userAgent)).parsedSafe<TmdbDetails>() }.getOrNull() ?: return null
        
        val poster = details.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val plot = details.overview

        return if (!isTv) newMovieLoadResponse(details.title ?: "EmbedMaster", url, TvType.Movie, id) {
            this.posterUrl = poster
            this.plot = plot
        } else newTvSeriesLoadResponse(details.name ?: "EmbedMaster", url, TvType.TvSeries, listOf(newEpisode(id) { name = "Tập 1" })) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        return EmbedMasterExtractor().invoke(data, subtitleCallback, callback)
    }

    private data class TmdbPage(val results: List<TmdbItem>?, @JsonProperty("total_pages") val totalPages: Int?)
    private data class TmdbItem(val id: Int?, val title: String?, val name: String?, @JsonProperty("media_type") val mediaType: String?, @JsonProperty("poster_path") val posterPath: String?, @JsonProperty("release_date") val releaseDate: String?, @JsonProperty("first_air_date") val firstAirDate: String?)
    private data class TmdbDetails(val title: String?, val name: String?, val overview: String?, @JsonProperty("poster_path") val posterPath: String?, @JsonProperty("release_date") val releaseDate: String?, @JsonProperty("first_air_date") val firstAirDate: String?)
}
