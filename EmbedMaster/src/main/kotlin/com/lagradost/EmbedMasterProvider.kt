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

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/movie/week?api_key=$tmdbKey" to "Phim thịnh hành",
        "$tmdbApi/trending/tv/week?api_key=$tmdbKey" to "Phim bộ thịnh hành",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Phim lẻ phổ biến"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page > 1) "${request.data}${if (request.data.contains("?")) "&" else "?"}page=$page" else request.data
        val response = runCatching { app.get(pageUrl).parsedSafe<TmdbPage>() }.getOrNull()
        val items = response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request.name, items, hasNext = (response?.totalPages ?: 1) > page)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val searchUrl = "$tmdbApi/search/multi?api_key=$tmdbKey&query=${URLEncoder.encode(query.trim(), "UTF-8")}"
        val response = runCatching { app.get(searchUrl).parsedSafe<TmdbPage>() }.getOrNull()
        return response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    private fun TmdbItem.toSearchResponse(): SearchResponse? {
        val tmdbId = id ?: return null
        val isTv = (mediaType == "tv" || (name != null && title == null))
        val displayTitle: String = (if (isTv) name ?: title else title ?: name) ?: return null
        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        
        return if (isTv) {
            newTvSeriesSearchResponse(displayTitle, "tv/$tmdbId", TvType.TvSeries) { 
                this.posterUrl = poster 
            }
        } else {
            newMovieSearchResponse(displayTitle, "movie/$tmdbId", TvType.Movie) { 
                this.posterUrl = poster 
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        // Tách ID số sạch sẽ: lấy cụm số cuối cùng trong URL
        val id = url.split("/").lastOrNull { it.all { c -> c.isDigit() } } ?: return null
        val isTv = url.contains("tv")
        val type = if (isTv) "tv" else "movie"
        
        val details = runCatching { app.get("$tmdbApi/$type/$id?api_key=$tmdbKey").parsedSafe<TmdbDetails>() }.getOrNull() ?: return null
        val displayTitle: String = (details.title ?: details.name) ?: "EmbedMaster"
        val poster = details.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }

        return if (!isTv) {
            // dataUrl chỉ truyền ID số duy nhất
            newMovieLoadResponse(displayTitle, url, TvType.Movie, id) {
                this.posterUrl = poster
                this.plot = details.overview
            }
        } else {
            newTvSeriesLoadResponse(displayTitle, url, TvType.TvSeries, listOf(newEpisode(id) { 
                this.name = "Tập 1"
                this.season = 1
                this.episode = 1
            })) {
                this.posterUrl = poster
                this.plot = details.overview
            }
        }
    }

    override suspend fun loadLinks(
        data: String, 
        isCasting: Boolean, 
        subtitleCallback: (SubtitleFile) -> Unit, 
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data lúc này là "1765072"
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
}
