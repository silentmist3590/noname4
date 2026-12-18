package com.lagradost

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder

class NxshaProvider : MainAPI() {
    override var mainUrl = "https://nxsha.space"
    override var name = "Nxsha"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val tmdbApi = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private val tmdbKey = "c3d997893bf55c01f39f821b53781547"

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/all/day?api_key=$tmdbKey" to "Xu hướng",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Phim lẻ",
        "$tmdbApi/tv/popular?api_key=$tmdbKey" to "Phim bộ"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val res = app.get("${request.data}&page=$page").parsed<TmdbPage>()
        val items = res.results?.mapNotNull { it.toSearchResponse() } ?: emptyList()
        return newHomePageResponse(request.name, items, true)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val res = app.get("$tmdbApi/search/multi?api_key=$tmdbKey&query=$encoded").parsed<TmdbPage>()
        return res.results?.mapNotNull { it.toSearchResponse() } ?: emptyList()
    }

    private fun TmdbItem.toSearchResponse(): SearchResponse? {
        val id = id ?: return null
        val isTv = mediaType == "tv"
        return if (isTv) {
            newTvSeriesSearchResponse(name ?: "", "tv:$id", TvType.TvSeries) { posterUrl = "https://image.tmdb.org/t/p/w500$posterPath" }
        } else {
            newMovieSearchResponse(title ?: "", "movie:$id", TvType.Movie) { posterUrl = "https://image.tmdb.org/t/p/w500$posterPath" }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfterLast(":")
        val isTv = url.startsWith("tv:")
        val details = app.get("$tmdbApi/${if (isTv) "tv" else "movie"}/$id?api_key=$tmdbKey&append_to_response=seasons").parsed<TmdbDetails>()
        val title = details.title ?: details.name ?: ""

        return if (isTv) {
            val eps = mutableListOf<Episode>()
            details.seasons?.filter { (it.seasonNumber ?: 0) > 0 }?.forEach { s ->
                for (i in 1..(s.episodeCount ?: 0)) {
                    eps.add(newEpisode("tv:$id:${s.seasonNumber}:$i") {
                        this.name = "Tập $i"; this.season = s.seasonNumber; this.episode = i
                    })
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) { posterUrl = "https://image.tmdb.org/t/p/w500${details.posterPath}" }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, "movie:$id") { posterUrl = "https://image.tmdb.org/t/p/w500${details.posterPath}" }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        return NxshaExtractor().invoke(data, subtitleCallback, callback)
    }

    data class TmdbPage(val results: List<TmdbItem>?)
    data class TmdbItem(val id: Int?, val title: String?, val name: String?, @JsonProperty("media_type") val mediaType: String?, @JsonProperty("poster_path") val posterPath: String?)
    data class TmdbDetails(val title: String?, val name: String?, @JsonProperty("poster_path") val posterPath: String?, val seasons: List<TmdbSeason>?)
    data class TmdbSeason(@JsonProperty("season_number") val seasonNumber: Int?, @JsonProperty("episode_count") val episodeCount: Int?)
}
