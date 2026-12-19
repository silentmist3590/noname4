package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import java.net.URLEncoder

class NxshaProvider : MainAPI() {
    override var mainUrl = NxshaConfig.SITE
    override var name = "Nxsha"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "trending/all/day" to "Xu hướng",
        "movie/popular" to "Phim lẻ",
        "tv/popular" to "Phim bộ",
        "discover/movie?with_genres=28&sort_by=popularity.desc" to "Hành động",
        "discover/movie?with_genres=35&sort_by=popularity.desc" to "Hài",
        "discover/movie?with_genres=10752&sort_by=popularity.desc" to "Chiến tranh",
        "discover/movie?with_genres=36&sort_by=popularity.desc" to "Lịch sử",
        "discover/movie?with_keywords=445&without_keywords=6443&include_adult=true&sort_by=popularity.desc" to "Pornography",
        "discover/movie?with_keywords=256466&without_keywords=6443&include_adult=true&sort_by=popularity.desc" to "Erotic"
    )

    private fun tmdbUrl(path: String, extra: String = ""): String {
        val sep = if (path.contains("?")) "&" else "?"
        return "${NxshaConfig.TMDB_API}/$path${sep}api_key=${NxshaConfig.TMDB_KEY}&language=${NxshaConfig.TMDB_LANG}$extra"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        try {
            val res = app.get(tmdbUrl(request.data, "&page=$page")).parsed<TmdbPage>()
            val forced = when {
                request.data.startsWith("movie") || request.data.startsWith("discover/movie") -> "movie"
                request.data.startsWith("tv") || request.data.startsWith("discover/tv") -> "tv"
                else -> null
            }
            val items = res.results.orEmpty().mapNotNull { it.toSearch(forced) }
            val hasNext = page < (res.totalPages ?: 1)
            return newHomePageResponse(request.name, items, hasNext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.reportError("Main", "Tải danh mục ${request.name} trang $page thất bại", e)
            throw e
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val res = app.get(tmdbUrl("search/multi", "&query=$q&include_adult=false")).parsed<TmdbPage>()
        return res.results.orEmpty()
            .filter { it.mediaType == "movie" || it.mediaType == "tv" }
            .mapNotNull { it.toSearch(null) }
    }

    private fun TmdbItem.toSearch(forced: String?): SearchResponse? {
        val tmdbId = id ?: return null
        val kind = mediaType ?: forced ?: return null
        val t = this.title ?: this.name ?: return null
        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        return when (kind) {
            "tv" -> newTvSeriesSearchResponse(t, "${NxshaConfig.SITE}/tv/$tmdbId", TvType.TvSeries) { posterUrl = poster }
            "movie" -> newMovieSearchResponse(t, "${NxshaConfig.SITE}/movie/$tmdbId", TvType.Movie) { posterUrl = poster }
            else -> null
        }
    }


    override suspend fun load(url: String): LoadResponse? {
        try {
            val t = NxshaConfig.parseTarget(url) ?: return null
            val path = if (t.isTv) "tv" else "movie"
            val details = app.get(tmdbUrl("$path/${t.id}", "&append_to_response=seasons")).parsed<TmdbDetails>()
            val title = details.title ?: details.name ?: ""
            val poster = details.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
            val plot = details.overview

            if (t.isTv) {
                val eps = mutableListOf<Episode>()
                details.seasons.orEmpty()
                    .filter { (it.seasonNumber ?: 0) > 0 }
                    .forEach { s ->
                        val sn = s.seasonNumber ?: return@forEach
                        for (i in 1..(s.episodeCount ?: 0)) {
                            eps.add(newEpisode("${NxshaConfig.SITE}/tv/${t.id}/$sn/$i") {
                                this.name = "Tập $i"
                                this.season = sn
                                this.episode = i
                            })
                        }
                    }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                    posterUrl = poster
                    this.plot = plot
                }
            }
            return newMovieLoadResponse(title, url, TvType.Movie, "${NxshaConfig.SITE}/movie/${t.id}") {
                posterUrl = poster
                this.plot = plot
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.reportError("Load", "Tải thông tin $url thất bại", e)
            throw e
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            NxshaExtractor().invoke(data, subtitleCallback, callback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.reportError("Links", "loadLinks thất bại: $data", e)
            false
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbPage(
        val results: List<TmdbItem>?,
        @JsonProperty("total_pages") val totalPages: Int?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbItem(
        val id: Int?,
        val title: String?,
        val name: String?,
        @JsonProperty("media_type") val mediaType: String?,
        @JsonProperty("poster_path") val posterPath: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbDetails(
        val title: String?,
        val name: String?,
        val overview: String?,
        @JsonProperty("poster_path") val posterPath: String?,
        val seasons: List<TmdbSeason>?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TmdbSeason(
        @JsonProperty("season_number") val seasonNumber: Int?,
        @JsonProperty("episode_count") val episodeCount: Int?
    )
}
