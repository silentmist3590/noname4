package com.lagradost

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.TvSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.utils.app
import com.lagradost.cloudstream3.utils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.addEpisodes
import java.net.URLEncoder

/**
 * EmbedMaster Provider - tương thích Cloudstream 4.5.2
 *
 * QUAN TRỌNG:
 * - ĐIỀN TMDB_API_KEY của bạn vào const bên dưới (key miễn phí tại themoviedb.org).
 * - Nếu code cũ của bạn đã có phần getMainPage/search/load chạy tốt với site catalog
 *   riêng thì cứ giữ nguyên phần đó, chỉ cần đảm bảo:
 *     + Các hàm override đều là "suspend fun"
 *     + "override var lang" (không phải val)
 *     + dataUrl truyền sang loadLinks có dạng "embedmaster:movie:<id>"
 *       hoặc "embedmaster:tv:<id>:<season>:<episode>"
 *   Phần đó không đổi thì EmbedMasterExtractor mới viết sẽ dùng được ngay.
 */
class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = listOf(
        MainPageRequest("Phim lẻ", mainUrl, false),
        MainPageRequest("Phim bộ", mainUrl, false)
    )

    private companion object {
        const val TMDB_API_KEY = "ĐIỀN_TMDB_API_KEY_CỦA_BẠN"
        const val TMDB_BASE = "https://api.themoviedb.org/3"
        const val POSTER_BASE = "https://image.tmdb.org/t/p/w500"
    }

    private fun tmdbKeyOk(): Boolean =
        TMDB_API_KEY.isNotBlank() && !TMDB_API_KEY.contains("ĐIỀN")

    private suspend fun tmdbGet(path: String): String {
        val sep = if (path.contains("?")) "&" else "?"
        return app.get("$TMDB_BASE$path${sep}api_key=$TMDB_API_KEY&language=vi-VN").text
    }

    private fun TmdbItem.toSearchResponse(): SearchResponse? {
        val itemId = id ?: return null
        val isTv = mediaType() == "tv"
        val title = if (isTv) (name ?: title) else (title ?: name) ?: return null
        val poster = posterPath?.let { POSTER_BASE + it }
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()
        val internalUrl = if (isTv) "tmdb:tv:$itemId" else "tmdb:movie:$itemId"
        return if (isTv) {
            TvSearchResponse(
                name = title,
                url = internalUrl,
                apiName = this@EmbedMasterProvider.name,
                type = TvType.TvSeries,
                posterUrl = poster,
                year = year
            )
        } else {
            MovieSearchResponse(
                name = title,
                url = internalUrl,
                apiName = this@EmbedMasterProvider.name,
                type = TvType.Movie,
                posterUrl = poster,
                year = year
            )
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse? {
        if (!tmdbKeyOk()) return HomePageResponse(listOf(HomePageList(request.name, emptyList())), false)

        val isTv = request.name.contains("bộ", ignoreCase = true) ||
            request.name.contains("tv", ignoreCase = true)
        val path = if (isTv) "/discover/tv?page=$page&sort_by=popularity.desc"
        else "/discover/movie?page=$page&sort_by=popularity.desc"

        val resp = parseJson<TmdbListResponse>(tmdbGet(path))
        val items = resp.results.orEmpty().mapNotNull { it.toSearchResponse() }
        return HomePageResponse(listOf(HomePageList(request.name, items)), items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        if (!tmdbKeyOk()) return emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        val resp = parseJson<TmdbListResponse>(tmdbGet("/search/multi?query=$q&page=1"))
        return resp.results.orEmpty()
            .filter { it.mediaType() == "movie" || it.mediaType() == "tv" }
            .mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        if (!tmdbKeyOk()) return null
        // url nội bộ dạng "tmdb:movie:969681" hoặc "tmdb:tv:1399"
        val parts = url.split(":")
        if (parts.size < 3) return null
        val type = parts[1]
        val tmdbId = parts[2]
        val detail = parseJson<TmdbDetail>(tmdbGet("/$type/$tmdbId"))
        val poster = detail.posterPath?.let { POSTER_BASE + it }
        val year = (detail.releaseDate ?: detail.firstAirDate)?.take(4)?.toIntOrNull()
        val tags = detail.genres.orEmpty().mapNotNull { it.name }

        return if (type == "tv") {
            val loadResp = TvSeriesLoadResponse(
                name = detail.name ?: detail.title ?: "Unknown",
                url = url,
                apiName = this.name,
                type = TvType.TvSeries,
                dataUrl = "embedmaster:tv:$tmdbId:1:1",
                posterUrl = poster,
                year = year,
                plot = detail.overview,
                tags = tags
            )
            // Sinh danh sách tập từ seasons của TMDB (bỏ season 0 - tập đặc biệt).
            // Giới hạn 600 tập để nhẹ RAM trên Android TV 1GB.
            val episodes = mutableListOf<Episode>()
            for (season in detail.seasons.orEmpty()) {
                val sn = season.seasonNumber ?: continue
                val ec = season.episodeCount ?: 0
                if (sn <= 0 || ec <= 0) continue
                for (e in 1..ec) {
                    if (episodes.size >= 600) break
                    episodes.add(
                        Episode(
                            data = "embedmaster:tv:$tmdbId:$sn:$e",
                            name = "Tập $e",
                            season = sn,
                            episode = e
                        )
                    )
                }
            }
            loadResp.addEpisodes(episodes)
            loadResp
        } else {
            MovieLoadResponse(
                name = detail.title ?: detail.name ?: "Unknown",
                url = url,
                apiName = this.name,
                type = TvType.Movie,
                dataUrl = "embedmaster:movie:$tmdbId",
                posterUrl = poster,
                year = year,
                plot = detail.overview,
                tags = tags
            )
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
}

// ---- Model TMDB (Jackson parseJson của Cloudstream tự bỏ qua field lạ) ----

data class TmdbListResponse(
    val results: List<TmdbItem>? = null,
    val page: Int? = null,
    val total_pages: Int? = null
)

data class TmdbItem(
    val id: Int? = null,
    val media_type: String? = null,
    val title: String? = null,
    val name: String? = null,
    val poster_path: String? = null,
    val overview: String? = null,
    val release_date: String? = null,
    val first_air_date: String? = null,
    val vote_average: Double? = null
) {
    fun mediaType(): String = media_type ?: if (name != null) "tv" else "movie"
}

data class TmdbDetail(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    val overview: String? = null,
    val poster_path: String? = null,
    val release_date: String? = null,
    val first_air_date: String? = null,
    val genres: List<TmdbGenre>? = null,
    val seasons: List<TmdbSeason>? = null
)

data class TmdbGenre(val name: String? = null)

data class TmdbSeason(
    val season_number: Int? = null,
    val episode_count: Int? = null,
    val name: String? = null
)
