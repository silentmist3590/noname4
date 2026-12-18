package com.lagradost

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder

class VidRiftProvider : MainAPI() {
    override var mainUrl = "https://vidrift.net"
    override var name = "VidRift"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val tmdbApi = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private val tmdbKey = "c3d997893bf55c01f39f821b53781547"

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/movie/week?api_key=$tmdbKey" to "Phim lẻ thịnh hành",
        "$tmdbApi/trending/tv/week?api_key=$tmdbKey" to "Phim bộ thịnh hành",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Phim lẻ phổ biến",
        "$tmdbApi/tv/popular?api_key=$tmdbKey" to "Phim bộ phổ biến"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page > 1) "${request.data}${if (request.data.contains("?")) "&" else "?"}page=$page" else request.data
        val response = runCatching { app.get(pageUrl).parsedSafe<TmdbPage>() }.getOrNull()
        val items = response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request.name, items, hasNext = (response?.totalPages ?: 1) > page)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = "$tmdbApi/search/multi?api_key=$tmdbKey&query=$encoded"
        val response = runCatching { app.get(searchUrl).parsedSafe<TmdbPage>() }.getOrNull()
        return response?.results.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    private fun TmdbItem.toSearchResponse(): SearchResponse? {
        val tmdbId = id ?: return null
        if (mediaType == "person") return null
        val isTv = mediaType == "tv" || (name != null && title == null)
        val displayTitle: String = (if (isTv) name ?: title else title ?: name) ?: return null
        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        
        return if (isTv) {
            newTvSeriesSearchResponse(displayTitle, "tv:$tmdbId", TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(displayTitle, "movie:$tmdbId", TvType.Movie) { this.posterUrl = poster }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfterLast(":")
        val isTv = url.startsWith("tv:")
        val type = if (isTv) "tv" else "movie"
        
        val details = runCatching { 
            app.get("$tmdbApi/$type/$id?api_key=$tmdbKey&append_to_response=seasons").parsedSafe<TmdbDetails>() 
        }.getOrNull() ?: return null
        
        val title = details.title ?: details.name ?: "VidRift"
        val poster = details.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val plot = details.overview
        val year = (details.releaseDate ?: details.firstAirDate)?.take(4)?.toIntOrNull()

        return if (!isTv) {
            // Đảm bảo truyền định dạng movie:ID
            newMovieLoadResponse(title, url, TvType.Movie, "movie:$id") {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        } else {
            val episodes = mutableListOf<Episode>()
            details.seasons?.filter { (it.seasonNumber ?: 0) > 0 }?.forEach { season ->
                val sNum = season.seasonNumber!!
                for (eNum in 1..(season.episodeCount ?: 0)) {
                    // Truyền định dạng chuẩn tv:ID:S:E để Extractor không bị nhầm
                    episodes.add(newEpisode("tv:$id:$sNum:$eNum") {
                        this.name = "Mùa $sNum - Tập $eNum"
                        this.season = sNum
                        this.episode = eNum
                    })
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        return VidRiftExtractor().invoke(data, subtitleCallback, callback)
    }

    data class TmdbPage(val results: List<TmdbItem>?, @JsonProperty("total_pages") val totalPages: Int?)
    data class TmdbItem(val id: Int?, val title: String?, val name: String?, @JsonProperty("media_type") val mediaType: String?, @JsonProperty("poster_path") val posterPath: String?, @JsonProperty("release_date") val releaseDate: String?, @JsonProperty("first_air_date") val firstAirDate: String?)
    data class TmdbDetails(val title: String?, val name: String?, val overview: String?, @JsonProperty("poster_path") val posterPath: String?, @JsonProperty("release_date") val releaseDate: String?, @JsonProperty("first_air_date") val firstAirDate: String?, val seasons: List<TmdbSeason>?)
    data class TmdbSeason(@JsonProperty("season_number") val seasonNumber: Int?, @JsonProperty("episode_count") val episodeCount: Int?)
}
