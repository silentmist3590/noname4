package com.vrock

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VrockProvider : MainAPI() {
    override var mainUrl = "https://vidrock.net"
    override var name = "Vrock"
    override var lang = "en"
    override val hasMainPage = true
    override var hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val usesWebView = false

    private val tmdbApi = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private val tmdbKey = "c3d997893bf55c01f39f821b53781547"
    private val UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    // Passphrase dùng để giải mã URL stream
    private val PASS_PHRASE = "x7k9mPqT2rWvY8zA5bC3nF6hJ2lK4mN9"

    override val mainPage = mainPageOf(
        "$tmdbApi/trending/all/week?api_key=$tmdbKey" to "Trending",
        "$tmdbApi/movie/popular?api_key=$tmdbKey" to "Popular Movies",
        "$tmdbApi/tv/popular?api_key=$tmdbKey" to "Popular TV"
    )

    private fun tmdbHeaders() = mapOf("User-Agent" to UA)
    private fun vrockHeaders() = mapOf(
        "User-Agent" to UA,
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/"
    )

    // ============================================================
    // SỬA LỖI 1: Hỗ trợ phân trang
    // ============================================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ClipboardLogger.reset()
        // Thêm tham số page vào URL TMDB
        val url = if (page > 1) "${request.data}&page=$page" else request.data

        val res = try {
            app.get(url, headers = tmdbHeaders()).parsedSafe<TmdbResponse>()
        } catch (_: Throwable) { null }

        val items = res?.results?.mapNotNull { it.toSearchResult() } ?: emptyList()

        // hasNext = true nếu trang hiện tại nhỏ hơn tổng số trang (TMDB trả về)
        val hasNext = (res?.totalPages ?: 1) > page
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    // ============================================================
    // SEARCH
    // ============================================================
    override suspend fun search(query: String): List<SearchResponse> {
        ClipboardLogger.reset()
        val url = "$tmdbApi/search/multi?api_key=$tmdbKey&query=${URLEncoder.encode(query, "UTF-8")}"
        val res = try {
            app.get(url, headers = tmdbHeaders()).parsedSafe<TmdbResponse>()
        } catch (_: Throwable) { null }
        return res?.results?.mapNotNull { it.toSearchResult() } ?: emptyList()
    }

    // ============================================================
    // SỬA LỖI 3: Xác định loại phim chính xác
    // ============================================================
    private fun TmdbItem.toSearchResult(): SearchResponse? {
        val tmdbId = id ?: return null
        val title = title ?: name ?: return null

        // Ưu tiên mediaType, nếu null thì dựa vào tên trường
        val isTv = when (mediaType) {
            "tv" -> true
            "movie" -> false
            else -> name != null && title == null // Nếu có "name" (TV) và không có "title" (Movie)
        }

        val poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

        return if (isTv) {
            newTvSeriesSearchResponse(title, "$mainUrl/tv/$tmdbId", TvType.TvSeries) {
                this.posterUrl = poster; this.year = year
            }
        } else {
            newMovieSearchResponse(title, "$mainUrl/movie/$tmdbId", TvType.Movie) {
                this.posterUrl = poster; this.year = year
            }
        }
    }

    // ============================================================
    // LOAD METADATA
    // ============================================================
    override suspend fun load(url: String): LoadResponse? {
        val isTv = url.contains("/tv/")
        val tmdbId = Regex("""/(movie|tv)/(\d+)""").find(url)?.groupValues?.get(2) ?: return null
        val type = if (isTv) "tv" else "movie"
        val metaUrl = "$tmdbApi/$type/$tmdbId?api_key=$tmdbKey"

        val meta = try {
            app.get(metaUrl, headers = tmdbHeaders()).parsedSafe<TmdbDetail>()
        } catch (_: Throwable) { null }

        val title = meta?.title ?: meta?.name ?: "Unknown"
        val poster = meta?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val plot = meta?.overview
        val year = (meta?.releaseDate ?: meta?.firstAirDate)?.take(4)?.toIntOrNull()

        val episodes = mutableListOf<Episode>()
        if (isTv) {
            try {
                val seasonUrl = "$tmdbApi/tv/$tmdbId/season/1?api_key=$tmdbKey"
                val season = app.get(seasonUrl, headers = tmdbHeaders()).parsedSafe<TmdbSeason>()
                season?.episodes?.forEach { ep ->
                    val epNum = ep.episodeNumber ?: return@forEach
                    episodes.add(newEpisode("$mainUrl/tv/$tmdbId/1/$epNum") {
                        this.name = "Tập $epNum"
                        this.season = 1
                        this.episode = epNum
                    })
                }
            } catch (_: Throwable) {}
        }

        return if (isTv) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster; this.plot = plot; this.year = year
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster; this.plot = plot; this.year = year
            }
        }
    }

    // ============================================================
    // SỬA LỖI 2: Giải mã URL stream
    // ============================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("=== PLAY ===", "data=$data")

        val isTv = data.contains("/tv/")
        val tmdbId = Regex("""/(movie|tv)/(\d+)""").find(data)?.groupValues?.get(2) ?: return false
        val season = if (isTv) Regex("""/tv/\d+/(\d+)/""").find(data)?.groupValues?.get(1)?.toIntOrNull() else null
        val episode = if (isTv) Regex("""/tv/\d+/\d+/(\d+)""").find(data)?.groupValues?.get(1)?.toIntOrNull() else null

        // Tải phụ đề (giữ nguyên)
        withTimeoutOrNull(8_000L) {
            val title = try {
                val type = if (isTv) "tv" else "movie"
                val meta = app.get("$tmdbApi/$type/$tmdbId?api_key=$tmdbKey", headers = tmdbHeaders()).parsedSafe<TmdbDetail>()
                meta?.title ?: meta?.name
            } catch (_: Throwable) { null }
            VrockSubtitleFetcher.fetchSubtitles(title, null, subtitleCallback)
        }

        // Xây dựng URL API
        val itemType = if (isTv) "tv" else "movie"
        val itemId = if (isTv && season != null && episode != null) "${tmdbId}_${season}_${episode}" else tmdbId
        val apiUrl = "$mainUrl/api/$itemType/$itemId"

        ClipboardLogger.logAndCopy("API", apiUrl)

        val json = try {
            val resp = app.get(apiUrl, headers = vrockHeaders()).text
            JSONObject(resp)
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("API-ERR", "${e.message?.take(80)}")
            return false
        }

        var emitted = false

        // Duyệt qua từng server lane trong response
        for (key in json.keys()) {
            val serverData = json.optJSONObject(key) ?: continue
            val rawUrl = serverData.optString("url", "")
            if (rawUrl.isBlank()) continue

            // Giải mã URL (AES-256-GCM)
            val decodedUrl = decryptUrl(rawUrl) ?: rawUrl // Nếu giải mã thất bại, thử dùng raw

            // Xử lý các loại URL
            when {
                // Playlist JSON (Atlas hoặc cdn.vidrock.store/playlist/)
                decodedUrl.contains("cdn.vidrock.store/playlist/", true) -> {
                    try {
                        val playlistResp = app.get(decodedUrl, headers = vrockHeaders()).text
                        val playlistArray = JSONArray(playlistResp)
                        for (i in 0 until playlistArray.length()) {
                            val stream = playlistArray.optJSONObject(i) ?: continue
                            val streamUrl = stream.optString("url", "")
                            if (streamUrl.isBlank()) continue
                            callback(
                                newExtractorLink(
                                    source = name,
                                    name = "$name • $key (${stream.optString("resolution", "?")}p)",
                                    url = streamUrl,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = "$mainUrl/"
                                    this.headers = vrockHeaders()
                                }
                            )
                            emitted = true
                        }
                    } catch (_: Throwable) {}
                }
                // HLS trực tiếp
                decodedUrl.contains(".m3u8", true) -> {
                    try {
                        val links = M3u8Helper.generateM3u8(
                            source = name,
                            streamUrl = decodedUrl,
                            referer = "$mainUrl/",
                            headers = vrockHeaders()
                        )
                        links.forEach { callback(it); emitted = true }
                        ClipboardLogger.logAndCopy("HLS", "✓ $key: ${links.size} qualities")
                    } catch (_: Throwable) {}
                }
                // MP4 trực tiếp
                decodedUrl.contains(".mp4", true) -> {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name • $key",
                            url = decodedUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "$mainUrl/"
                            this.headers = vrockHeaders()
                        }
                    )
                    emitted = true
                }
            }
        }

        if (!emitted) ClipboardLogger.logAndCopy("LINKS", "❌ Không có stream nào")
        return emitted
    }

    // ============================================================
    // HÀM GIẢI MÃ AES-256-GCM
    // ============================================================
    private fun decryptUrl(encrypted: String): String? {
        return try {
            val keyBytes = PASS_PHRASE.toByteArray(Charsets.UTF_8)
            val ivBytes = PASS_PHRASE.substring(0, 16).toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = GCMParameterSpec(128, ivBytes)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), spec)

            // Chuỗi ciphertext có thể ở dạng Base64 URL-safe, cần chuyển đổi
            val normalized = encrypted.replace('-', '+').replace('_', '/')
            val decoded = android.util.Base64.decode(normalized, android.util.Base64.DEFAULT)
            String(cipher.doFinal(decoded), Charsets.UTF_8)
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("DECRYPT", "Lỗi: ${e.message?.take(80)}")
            null
        }
    }

    // ============================================================
    // TMDB Data Classes (thêm totalPages)
    // ============================================================
    data class TmdbResponse(
        val results: List<TmdbItem>?,
        @com.fasterxml.jackson.annotation.JsonProperty("total_pages") val totalPages: Int?
    )
    data class TmdbItem(
        val id: Int?, val title: String?, val name: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("media_type") val mediaType: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("poster_path") val posterPath: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("release_date") val releaseDate: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("first_air_date") val firstAirDate: String?
    )
    data class TmdbDetail(
        val id: Int?, val title: String?, val name: String?, val overview: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("poster_path") val posterPath: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("release_date") val releaseDate: String?,
        @com.fasterxml.jackson.annotation.JsonProperty("first_air_date") val firstAirDate: String?
    )
    data class TmdbSeason(val episodes: List<TmdbEpisode>?)
    data class TmdbEpisode(
        @com.fasterxml.jackson.annotation.JsonProperty("episode_number") val episodeNumber: Int?
    )
}
