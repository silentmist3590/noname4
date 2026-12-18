package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class VidRiftProvider : MainAPI() {
    override var mainUrl = "https://vidrift.net"
    override var name = "VidRift"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val tmdbHosts = listOf(
        "https://tmdb-proxy.silentmist3590.workers.dev/3",
        "https://api.themoviedb.org/3",
        "https://api.tmdb.org/3"
    )
    private val tmdbKey = "c3d997893bf55c01f39f821b53781547"

    override val mainPage = mainPageOf(
        "/trending/movie/week" to "Phim lẻ thịnh hành",
        "/trending/tv/week" to "Phim bộ thịnh hành",
        "/movie/popular" to "Phim lẻ phổ biến",
        "/tv/popular" to "Phim bộ phổ biến",
        "/discover/tv?with_genres=16&with_original_language=ja&sort_by=popularity.desc" to "Anime thịnh hành",
        "/movie/top_rated" to "Phim lẻ đánh giá cao",
        "/tv/top_rated" to "Phim bộ đánh giá cao"
    )

    private suspend fun tmdbGetJson(pathAndQuery: String): JSONObject? {
        val sep = if (pathAndQuery.contains("?")) "&" else "?"
        for (host in tmdbHosts) {
            val url = "$host$pathAndQuery${sep}api_key=$tmdbKey"
            try {
                val text = app.get(url, timeout = 15L).text
                if (text.trimStart().startsWith("{")) {
                    val obj = JSONObject(text)
                    if (!obj.has("success") || obj.optBoolean("success", true)) {
                        return obj
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun parseYear(dateStr: String?): Int? {
        if (dateStr.isNullOrBlank() || dateStr.length < 4) return null
        return dateStr.substring(0, 4).toIntOrNull()
    }

    private fun inferDefaultIsTv(path: String): Boolean? = when {
        path.contains("/tv") -> true
        path.contains("/movie") -> false
        else -> null
    }

    private fun JSONObject.toSearchResponse(defaultIsTv: Boolean? = null): SearchResponse? {
        val tmdbId = optInt("id", -1).takeIf { it > 0 } ?: return null
        val mediaType = optString("media_type", "").lowercase()
        if (mediaType == "person") return null

        val isTv = when (mediaType) {
            "tv" -> true
            "movie" -> false
            else -> defaultIsTv ?: (optString("name", "").isNotBlank() && optString("title", "").isBlank())
        }

        val displayTitle = if (isTv) {
            optString("name", "").ifBlank { optString("title", "") }
        } else {
            optString("title", "").ifBlank { optString("name", "") }
        }.ifBlank { return null }

        val posterPath = optString("poster_path", "").takeIf { it.isNotBlank() && it != "null" }
        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val year = parseYear(optString(if (isTv) "first_air_date" else "release_date", ""))
        // Dùng URL https:// chuẩn để tránh CloudStream fixUrl() làm biến dạng chuỗi "tv:ID" / "movie:ID"
        val itemUrl = if (isTv) "$mainUrl/tv/$tmdbId" else "$mainUrl/movie/$tmdbId"

        return if (isTv) {
            newTvSeriesSearchResponse(displayTitle, itemUrl, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(displayTitle, itemUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val path = if (page > 1) "${request.data}${sep}page=$page" else request.data
        val json = tmdbGetJson(path)
        val results = json?.optJSONArray("results") ?: JSONArray()
        val defaultIsTv = inferDefaultIsTv(request.data)

        val items = ArrayList<SearchResponse>(results.length())
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            obj.toSearchResponse(defaultIsTv)?.let { items.add(it) }
        }
        val totalPages = json?.optInt("total_pages", 1) ?: 1
        return newHomePageResponse(request.name, items, hasNext = totalPages > page)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val json = tmdbGetJson("/search/multi?query=$encoded")
        val results = json?.optJSONArray("results") ?: JSONArray()
        val items = ArrayList<SearchResponse>(results.length())
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            obj.toSearchResponse(null)?.let { items.add(it) }
        }
        return items
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = VidRiftExtractor.parseMediaRef(url) ?: return null
        val isTv = ref.type == "tv"
        val id = ref.id

        val details = tmdbGetJson("/${ref.type}/$id") ?: return null
        val viDetails = tmdbGetJson("/${ref.type}/$id?language=vi-VN")

        val title = details.optString("title", "")
            .ifBlank { details.optString("name", "") }
            .ifBlank { viDetails?.optString("title", "").orEmpty() }
            .ifBlank { viDetails?.optString("name", "").orEmpty() }
            .ifBlank { "VidRift" }

        val plot = viDetails?.optString("overview", "")
            ?.takeIf { it.isNotBlank() && it != "null" }
            ?: details.optString("overview", "").takeIf { it.isNotBlank() && it != "null" }

        val poster = details.optString("poster_path", "")
            .takeIf { it.isNotBlank() && it != "null" }
            ?.let { "https://image.tmdb.org/t/p/w500$it" }

        val backdrop = details.optString("backdrop_path", "")
            .takeIf { it.isNotBlank() && it != "null" }
            ?.let { "https://image.tmdb.org/t/p/w1280$it" }

        val year = parseYear(details.optString(if (isTv) "first_air_date" else "release_date", ""))

        val genresJson = details.optJSONArray("genres") ?: JSONArray()
        val genres = mutableListOf<String>()
        for (i in 0 until genresJson.length()) {
            val g = genresJson.optJSONObject(i)?.optString("name", "")?.trim()
            if (!g.isNullOrEmpty()) genres.add(g)
        }

        val canonicalUrl = "$mainUrl/${ref.type}/$id"

        if (!isTv) {
            val runtime = details.optInt("runtime", 0).takeIf { it > 0 }
            val dataUrl = "$mainUrl/ep/movie/$id"
            return newMovieLoadResponse(title, canonicalUrl, TvType.Movie, dataUrl) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.duration = runtime
                this.tags = genres
                this.comingSoon = false
            }
        } else {
            val showStatus = when (details.optString("status", "").lowercase()) {
                "ended", "canceled" -> ShowStatus.Completed
                else -> ShowStatus.Ongoing
            }

            val seasonsJson = details.optJSONArray("seasons") ?: JSONArray()
            val seasonPairs = mutableListOf<Pair<Int, Int>>()
            val specialsPairs = mutableListOf<Pair<Int, Int>>()
            for (i in 0 until seasonsJson.length()) {
                val s = seasonsJson.optJSONObject(i) ?: continue
                val sNum = s.optInt("season_number", -1)
                val epCount = s.optInt("episode_count", 0)
                if (sNum > 0 && epCount > 0) {
                    seasonPairs.add(sNum to epCount)
                } else if (sNum == 0 && epCount > 0) {
                    specialsPairs.add(0 to epCount)
                }
            }
            val targetSeasons = (if (seasonPairs.isNotEmpty()) seasonPairs else specialsPairs)
                .sortedBy { it.first }

            val episodes = targetSeasons.amap { (sNum, epCount) ->
                val list = mutableListOf<Episode>()
                val seasonJson = tmdbGetJson("/tv/$id/season/$sNum")
                val epArray = seasonJson?.optJSONArray("episodes")
                if (epArray != null && epArray.length() > 0) {
                    for (ei in 0 until epArray.length()) {
                        val ep = epArray.optJSONObject(ei) ?: continue
                        val eNum = ep.optInt("episode_number", ei + 1)
                        val epName = ep.optString("name", "").trim().ifBlank { "Tập $eNum" }
                        val epPlot = ep.optString("overview", "").takeIf { it.isNotBlank() && it != "null" }
                        val epPoster = ep.optString("still_path", "")
                            .takeIf { it.isNotBlank() && it != "null" }
                            ?.let { "https://image.tmdb.org/t/p/w500$it" }
                        val epData = "$mainUrl/ep/tv/$id/$sNum/$eNum"
                        list.add(
                            newEpisode(epData) {
                                this.name = epName
                                this.season = sNum
                                this.episode = eNum
                                this.posterUrl = epPoster
                                this.description = epPlot
                            }
                        )
                    }
                } else {
                    for (eNum in 1..epCount) {
                        val epData = "$mainUrl/ep/tv/$id/$sNum/$eNum"
                        list.add(
                            newEpisode(epData) {
                                this.name = "Tập $eNum"
                                this.season = sNum
                                this.episode = eNum
                            }
                        )
                    }
                }
                list
            }.flatten()
                .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
                .toMutableList()

            if (episodes.isEmpty()) {
                val totalEps = details.optInt("number_of_episodes", 1).coerceIn(1, 50)
                for (eNum in 1..totalEps) {
                    val epData = "$mainUrl/ep/tv/$id/1/$eNum"
                    episodes.add(
                        newEpisode(epData) {
                            this.name = "Tập $eNum"
                            this.season = 1
                            this.episode = eNum
                        }
                    )
                }
            }

            return newTvSeriesLoadResponse(title, canonicalUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.showStatus = showStatus
                this.tags = genres
                this.comingSoon = false
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return VidRiftExtractor().invoke(data, subtitleCallback, callback)
    }
}
