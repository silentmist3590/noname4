package com.lagradost.motphimss

import com.cloudstream.app.util.Logger
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeOutException

/**
 * Main plugin class for motphimss.com
 * Cloudstream 4.5.2 compatible
 * Optimized for Android TV 1GB RAM, Android 7
 */
class MotphimssPlugin {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** Cloudflare headers to bypass protection */
    private val cloudflareHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 7.0; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "https://motphimss.com/",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    /** Base URL for motphimss.com */
    private val BASE_URL = "https://motphimss.com"

    /**
     * Fetch categories from motphimss.com
     * Returns list of category names with URLs
     */
    suspend fun fetchCategories(): List<CategoryItem> {
        try {
            val request = Request.Builder()
                .url("$BASE_URL/phim")
                .get()
                .headers(Headers.of(cloudflareHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Logger.w("Motphimss", "Failed to fetch categories: ${response.code}")
                return emptyList()
            }

            val html = response.body?.string() ?: return emptyList()
            return parseCategories(html)
        } catch (e: IOException) {
            Logger.e("Motphimss", "IO Error fetching categories", e)
            return emptyList()
        } catch (e: Exception) {
            Logger.e("Motphimss", "Error fetching categories", e)
            return emptyList()
        }
    }

    /**
     * Parse HTML to extract categories
     */
    private fun parseCategories(html: String): List<CategoryItem> {
        // Categories typically in navigation or sidebar
        val categories = mutableListOf<CategoryItem>()

        // Try to find category links - adjust selector based on actual site structure
        val pattern = """<a\s+[^>]*href="([^"]*phim[^"]*)"[^>]*>([^<<|caret>]+)</a>""".toRegex()
        val matches = pattern.findAll(html)

        matches.forEach { match ->
            val url = match.groupValue(1)
            val title = match.groupValue(2).trim()
            if (url.isNotEmpty() && title.isNotEmpty() && !title.contains("Skip")) {
                categories.add(CategoryItem(title, "$BASE_URL$url"))
            }
        }

        return categories
    }

    /**
     * Fetch videos from a specific category
     * Handles infinite scroll / load more functionality
     */
    suspend fun fetchVideos(categoryUrl: String, page: Int = 1): VideoResult {
        try {
            val request = Request.Builder()
                .url("$categoryUrl?page=$page")
                .get()
                .headers(Headers.of(cloudflareHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                return VideoResult(emptyList(), 0, false)
            }

            val html = response.body?.string() ?: return VideoResult(emptyList(), 0, false)
            return parseVideos(html)
        } catch (e: IOException) {
            Logger.e("Motphimss", "IO Error fetching videos", e)
            return VideoResult(emptyList(), 0, false)
        } catch (e: Exception) {
            Logger.e("Motphimss", "Error fetching videos", e)
            return VideoResult(emptyList(), 0, false)
        }
    }

    /**
     * Parse video items from category page HTML
     */
    private fun parseVideos(html: String): VideoResult {
        val videos = mutableListOf<VideoItem>()
        val hasNextPage = StringBuilder()

        // Pattern to find video items in the grid/list
        val videoPattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?<h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?<img[^>]*src="([^"]*)"[^>]*>""".toRegex()

        val matches = videoPattern.matchAll(html)

        var index = 0
        for (match in matches) {
            val videoUrl = match.groupValue(1)
            val title = match.groupValue(2).trim()
            val thumbnail = match.groupValue(3)

            if (videoUrl.isNotEmpty() && title.isNotEmpty()) {
                videos.add(VideoItem(
                    id = index++, // Simple ID generation
                    title = title,
                    thumbnail = thumbnail,
                    category = "motphimss"
                ))
            }
        }

        // Check for next page (infinite scroll indicator)
        if (html.contains("next") || html.contains("page-numbers") || html.contains("load-more")) {
            hasNextPage.append("true")
        }

        return VideoResult(videos, videos.size, hasNextPage.toString().toBoolean())
    }

    /**
     * Fetch subtitle files for a video
     * Tries multiple sources: opensub, subdl, wyzie sub
     * Returns 2 Vietnamese + 2 English subtitles (if no Vietnamese available)
     */
    suspend fun fetchSubtitles(videoTitle: String, videoId: Int): List<SubtitleItem> {
        // Try Vietnamese subtitles first from all sources
        val vietSubs = mutableListOf<SubtitleItem>()

        // Try opensub for Vietnamese
        val opensubViet = tryOpensubSubtitle(videoTitle, "vi")
        vietSubs.addAll(opensubViet ?: emptyList())

        // Try subdl for Vietnamese
        val subdlViet = trySubdlSubtitle(videoTitle, "vi")
        vietSubs.addAll(subdlViet ?: emptyList())

        // Try wyzie for Vietnamese
        val wyzieViet = tryWyzieSubtitle(videoTitle, "vi")
        vietSubs.addAll(wyzieViet ?: emptyList())

        // Deduplicate
        val uniqueViet = vietSubs.distinctBy { it.fileUrl }

        // If we have Vietnamese, return 2 Ví
        if (uniqueViet.size >= 2) {
            return uniqueViet.take(2)
        }

        // If not enough Vietnamese, try English from all sources
        val engSubs = mutableListOf<SubtitleItem>()

        val opensubEng = tryOpensubSubtitle(videoTitle, "en")
        engSubs.addAll(opensubEng ?: emptyList())

        val subdlEng = trySubdlSubtitle(videoTitle, "en")
        engSubs.addAll(subdlEng ?: emptyList())

        val wyzieEng = tryWyzieSubtitle(videoTitle, "en")
        engSubs.addAll(wyzieEng ?: emptyList())

        val uniqueEng = engSubs.distinctBy { it.fileUrl }

        // Return what we have: (2-Viet or all-Viet) + (2-Eng or all-Eng)
        val result = mutableListOf<SubtitleItem>()

        // Add up to 2 Vietnamese
        uniqueViet.take(2).forEach { result.add(it) }

        // Add up to 2 English
        uniqueEng.take(2).forEach { result.add(it) }

        return result
    }

    /** Try a specific subtitle source */
    private fun tryOpensubSubtitle(videoTitle: String, lang: String): List<SubtitleItem>? {
        try {
            val url = "https://api.opensubtitle.org/api/v1.0/subtitles?languages=$lang&query=${encode(videoTitle)}"
            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return null

            val json = response.body?.string()
            // Parse JSON response from opensubtitle
            return parseOpensubResponse(json)
        } catch (e: IOException) {
            Logger.w("Subtitle", "IO Error fetching from opensubtitle: ${e.message}")
            return null
        } catch (e: Exception) {
            Logger.w("Subtitle", "Error fetching from opensubtitle: ${e.message}")
            return null
        }
    }

    /** Try subdl API for subtitles */
    private fun trySubdlSubtitle(videoTitle: String, lang: String): List<SubtitleItem>? {
        try {
            val url = "https://api.subdl.com/v1/search?query=${encode(videoTitle)}&language=$lang"
            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return null

            val json = response.body?.string()
            return parseSubdlResponse(json)
        } catch (e: IOException) {
            Logger.w("Subtitle", "IO Error fetching from subdl: ${e.message}")
            return null
        } catch (e: Exception) {
            Logger.w("Subtitle", "Error fetching from subdl: ${e.message}")
            return null
        }
    }

    /** Try wyzie API for subtitles */
    private fun tryWyzieSubtitle(videoTitle: String, lang: String): List<SubtitleItem>? {
        try {
            val url = "https://api.wyziesub.com/v1/search?query=${encode(videoTitle)}&lang=$lang"
            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return null

            val json = response.body?.string()
            return parseWyzieResponse(json)
        } catch (e: IOException) {
            Logger.w("Subtitle", "IO Error fetching from wyzie: ${e.message}")
            return null
        } catch (e: Exception) {
            Logger.w("Subtitle", "Error fetching from wyzie: ${e.message}")
            return null
        }
    }

    /** Parse opensubtitle response */
    private fun parseOpensubResponse(json: String?): List<SubtitleItem> {
        // Implementation depends on actual opensubtitle API response format
        return if (json != null && json.isNotEmpty()) {
            // Parse and return list of SubtitleItem
            emptyList()
        } else {
            emptyList()
        }
    }

    /** Parse subdl response */
    private fun parseSubdlResponse(json: String?): List<SubtitleItem> {
        return if (json != null && json.isNotEmpty()) {
            // Parse and return list of SubtitleItem
            emptyList()
        } else {
            emptyList()
        }
    }

    /** Parse wyzie response */
    private fun parseWyzieResponse(json: String?): List<SubtitleItem> {
        return if (json != null && json.isNotEmpty()) {
            // Parse and return list of SubtitleItem
            emptyList()
        } else {
            emptyList()
        }
    }

    /** Encode URL parameter */
    private fun encode(s: String): String {
        return java.net.URLEncoder.encode(s)
    }
}

/** Data class for category items */
data class CategoryItem(
    val title: String,
    val url: String
)

/** Data class for video items */
data class VideoItem(
    val id: Int,
    val title: String,
    val thumbnail: String?,
    val category: String
)

/** Data class for video result */
data class VideoResult(
    val videos: List<VideoItem>,
    val count: Int,
    val hasNextPage: Boolean
)

/** Data class for subtitle items */
data class SubtitleItem(
    val fileUrl: String,
    val language: String,
    val format: String = "srt"
)

/** Data class for stream result */
data class StreamResult(
    val streamUrl: String?,
    val error: String?
)