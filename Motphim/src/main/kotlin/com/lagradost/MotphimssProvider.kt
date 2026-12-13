package com.lagradost.motphimss

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class MotphimssProvider : MainAPI() {
    override var name = "Motphimss"
    override var mainUrl = "https://motphimss.com"
    override var supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "vi"
    override var hasMainPage = true

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override val mainPage = listOf(
        MainPageList("Phim Mới", "$mainUrl/phim", true),
        MainPageList("Phim Lẻ", "$mainUrl/phim-le", true),
        MainPageList("Phim Bộ", "$mainUrl/phim-bo", true)
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val items = mutableListOf<HomePageList>()
        for (mainPageList in request.data!!) {
            val url = mainPageList.url
            val response = httpClient.newCall(
                Request.Builder().url("$url?page=$page").get().build()
            ).execute()
            val html = response.body?.string() ?: continue
            val videos = MotphimssPlugin().parseVideosForProvider(html)
            items.add(HomePageList(mainPageList.name, videos))
        }
        return HomePageResponse(items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=${java.net.URLEncoder.encode(query)}"
        val response = httpClient.newCall(
            Request.Builder().url(url).get().build()
        ).execute()
        val html = response.body?.string() ?: return emptyList()
        return parseSearchResults(html)
    }

    override suspend fun load(url: String): LoadResponse {
        val response = httpClient.newCall(
            Request.Builder().url(url).get().build()
        ).execute()
        val html = response.body?.string() ?: throw Exception("Failed to load")

        val title = parseTitle(html)
        val poster = parsePoster(html)
        val plot = parsePlot(html)
        val episodes = parseEpisodes(html)

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = httpClient.newCall(
            Request.Builder().url(data).get().build()
        ).execute()
        val html = response.body?.string() ?: return false
        val streamUrl = extractStreamUrl(html)
        if (streamUrl.isNotEmpty()) {
            callback(
                newExtractorLink(
                    "Motphimss",
                    "Motphimss",
                    streamUrl,
                    ExtractorLinkType.M3U8
                ) {
                    this.quality = Qualities.P1080.value
                }
            )
            return true
        }
        return false
    }

    private fun parseTitle(html: String): String {
        val pattern = """<h1[^>]*>([^<]+)</h1>""".toRegex()
        return pattern.find(html)?.groupValues?.get(1)?.trim() ?: "Unknown"
    }

    private fun parsePoster(html: String): String? {
        val pattern = """<img[^>]*class="[^"]*poster[^"]*"[^>]*src="([^"]*)" """.toRegex()
        return pattern.find(html)?.groupValues?.get(1)
    }

    private fun parsePlot(html: String): String? {
        val pattern = """<div[^>]*class="[^"]*plot[^"]*"[^>]*>([^<]+)</div>""".toRegex()
        return pattern.find(html)?.groupValues?.get(1)?.trim()
    }

    private fun parseEpisodes(html: String): List<Episode> {
        val episodes = mutableListOf<Episode>()
        val pattern = """<a[^>]*href="([^"]*)"[^>]*>([^<]+)</a>""".toRegex()
        for (match in pattern.findAll(html)) {
            val url = match.groupValues[1]
            val title = match.groupValues[2].trim()
            if (url.contains("/tap-") || url.contains("/episode-")) {
                episodes.add(Episode(url, title))
            }
        }
        return episodes
    }

    private fun parseSearchResults(html: String): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val pattern = """<a[^>]*href="([^"]*phim[^"]*)"[^>]*>.*?<h3[^>]*>([^<]+)</h3>""".toRegex()
        for (match in pattern.findAll(html)) {
            val url = match.groupValues[1]
            val title = match.groupValues[2].trim()
            if (url.isNotEmpty() && title.isNotEmpty()) {
                results.add(newMovieSearchResponse(title, url, TvType.Movie) {
                    this.posterUrl = null
                })
            }
        }
        return results
    }

    private fun extractStreamUrl(html: String): String {
        val patterns = listOf(
            """<source[^>]*src="([^"]*)"[^>]*type="video/mp4"""",
            """<video[^>]*src="([^"]*)"[^>]*>"""
        )
        for (pattern in patterns) {
            val regex = pattern.toRegex()
            val match = regex.find(html)
            if (match != null) {
                val url = match.groupValues[1]
                if (url.isNotEmpty() && !url.contains("javascript:")) {
                    return url
                }
            }
        }
        return ""
    }
}

// Extension function for MotphimssPlugin to parse videos for provider
fun MotphimssPlugin.parseVideosForProvider(html: String): List<HomePageVideo> {
    val videos = mutableListOf<HomePageVideo>()
    val videoPattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?<h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?<img[^>]*src="([^"]*)"[^>]*>""".toRegex()
    for (match in videoPattern.findAll(html)) {
        val url = match.groupValues[1]
        val title = match.groupValues[2].trim()
        val poster = match.groupValues[3]
        if (url.isNotEmpty() && title.isNotEmpty()) {
            videos.add(HomePageVideo(title, url, poster, null, null, null))
        }
    }
    return videos
}
