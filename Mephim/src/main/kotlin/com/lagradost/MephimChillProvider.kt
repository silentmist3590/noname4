package com.lagradost.cloudstream3.plugins.mephimchill

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.app
import org.json.JSONObject

class MephimChillProvider(
    private val appContext: Context
) : MainAPI() {

    override var mainUrl = "https://mephimchill.online"
    override var name = "Mê Phim Chill"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama
    )

    override val mainPage = mainPageOf(
        "$mainUrl/the-loai/hanh-dong" to "Hành Động",
        "$mainUrl/the-loai/phim-hai" to "Hài",
        "$mainUrl/the-loai/co-trang" to "Cổ Trang",
        "$mainUrl/the-loai/chien-tranh" to "Chiến Tranh",
        "$mainUrl/the-loai/phim-18" to "Phim 18+"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "${request.data}?page=$page"
        val response = app.get(url).text
        val json = runCatching { JSONObject(response) }.getOrNull()
            ?: return newHomePageResponse(request.name, emptyList())

        val items = json.optJSONObject("data")?.optJSONArray("items")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val slug = obj.optString("slug")
                val title = obj.optString("name")
                val poster = obj.optString("poster_url")
                val year = obj.optString("year").toIntOrNull()
                newMovieSearchResponse(title, "$mainUrl/phim/$slug", TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                }
            }
        } ?: emptyList()

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/api/movies?search=$query"
        val response = app.get(url).text
        val json = runCatching { JSONObject(response) }.getOrNull() ?: return emptyList()

        return json.optJSONObject("data")?.optJSONArray("items")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val slug = obj.optString("slug")
                val title = obj.optString("name")
                val poster = obj.optString("poster_url")
                newMovieSearchResponse(title, "$mainUrl/phim/$slug", TvType.Movie) {
                    this.posterUrl = poster
                }
            }
        } ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = url.substringAfterLast("/")
        val apiUrl = "$mainUrl/api/movies/$slug"
        val response = app.get(apiUrl).text
        val json = runCatching { JSONObject(response) }.getOrNull()
            ?: return null

        val data = json.optJSONObject("data") ?: return null
        val title = data.optString("name")
        val poster = data.optString("poster_url")
        val description = data.optString("content")
        val year = data.optString("year").toIntOrNull()
        val episodesJson = data.optJSONArray("episodes")

        val episodes = mutableListOf<Episode>()
        if (episodesJson != null) {
            for (i in 0 until episodesJson.length()) {
                val epObj = episodesJson.optJSONObject(i) ?: continue
                val epName = epObj.optString("name")
                val epSlug = epObj.optString("slug")
                val epUrl = "$mainUrl/phim/$slug/$epSlug"
                episodes.add(newEpisode(epUrl) {
                    this.name = epName
                    this.episode = i + 1
                })
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val slug = data.substringAfterLast("/")
            val apiUrl = "$mainUrl/api/movies/$slug"
            val response = app.get(apiUrl).text
            val json = runCatching { JSONObject(response) }.getOrNull() ?: return false

            val episodes = json.optJSONObject("data")?.optJSONArray("episodes")
            if (episodes != null) {
                for (i in 0 until episodes.length()) {
                    val epObj = episodes.optJSONObject(i) ?: continue
                    val servers = epObj.optJSONArray("server_data")
                    if (servers != null) {
                        for (j in 0 until servers.length()) {
                            val serverObj = servers.optJSONObject(j) ?: continue
                            val link = serverObj.optString("link_m3u8")
                            if (link.isNotEmpty()) {
                                callback(
                                    newExtractorLink(
                                        source = name,
                                        name = serverObj.optString("server_name"),
                                        url = link,
                                        type = ExtractorLinkType.M3U8
                                    )
                                )
                            }
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            println("MephimChill: loadLinks error: ${e.message}")
            false
        }
    }
}
