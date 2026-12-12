package com.example.cloudstream.plugin.motphimss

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
        // Pattern: look for links in nav, category sections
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
        val pattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?<h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?<img[^>]*src="([^"]*)"[^>]*>""".toRegex()

        val matches = pattern.matchAll(html)

        for (match in matches) {
            val videoUrl = match.groupValue(1)
            val title = match.groupValue(2).trim()
            val thumbnail = match.groupValue(3)

            if (videoUrl.isNotEmpty() && title.isNotEmpty()) {
                videos.add(VideoItem(
                    id = title.hashCode(), // Simple ID generation
                    title = title,
                    thumbnail = thumbnail,
                    category = "motphimss"
                ))
            }
        }

        // Check for next page (infinite scroll indicator)
        val hasNextPage = html.contains("next page") || html.contains("load more") || html.contains("page-numbers current")

        return VideoResult(videos, videos.size, hasNextPage)
    }

    /**
     * Fetch subtitle files for a video
     * Tries opensub, subdl, wyzie sub in order
     */
    suspend fun fetchSubtitles(videoId: Int): List<SubtitleItem> {
        // Try Vietnamese subtitles first
        vietSubs = trySubtitleSource("opensub", videoId) ?: trySubtitleSource("subdl", videoId) ?: trySubtitleSource("wyzie", videoId)

        // If no Vietnamese, try English
        val anhSubs = if (vietSubs.isEmpty()) {
            trySubtitleSource("opensub", videoId, "en") ?: trySubtitleSource("subdl", videoId, "en") ?: trySubtitleSource("wyzie", videoId, "en")
        } else {
            emptyList()
        }

        // Return 2 Việt + 2 Anh (sắp xếp theo relevance)
        return (vietSubs.take(2) + anhSubs.take(2)).distinct()
    }

    /** Try a specific subtitle source */
    private fun trySubtitleSource(source: String, videoId: Int, lang: String = "vi"): List<SubtitleItem>? {
        try {
            // Implementation depends on each subtitle API
            // Opensub, Subdl, Wyzie each have different APIs
            // This is a skeleton - implement actual API calls
            return null
        } catch (e: Exception) {
            Logger.w("Motphimss", "Failed to fetch subtitles from $source")
            return null
        }
    }

    /**
     * Fetch video stream URL with selected quality
     * Handles Cloudflare protection and referer/cookie requirements
     */
    suspend fun fetchStreamUrl(videoId: Int, quality: String): StreamResult {
        try {
            // Build request with appropriate headers
            val baseUrl = getVideoBaseUrl(videoId)

            val request = Request.Builder()
                .url(baseUrl)
                .get()
                .headers(Headers.of(
                    cloudflareHeaders + mapOf(
                        "Referer" to "$BASE_URL/phim/${videoId}", // Referer from category page
                        "Accept" to "video/mp4, video/x-m4v, video/*",
                        "Accept-Language" to "vi-VN,vi;q=0.9"
                    )
                ))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                return StreamResult(null, "Failed to fetch stream: ${response.code}")
            }

            val redirectUrl = response.header("Location")
            if (redirectUrl != null) {
                return StreamResult(redirectUrl, null)
            }

            // Return direct URL if no redirect
            val directUrl = response.body?.string() ?: return StreamResult(null, "Empty response")
            return StreamResult(directUrl, null)
        } catch (e: IOException) {
            Logger.e("Motphimss", "IO Error fetching stream URL", e)
            return StreamResult(null, "IO Error: ${e.message}")
        } catch (e: Exception) {
            Logger.e("Motphimss", "Error fetching stream URL", e)
            return StreamResult(null, e.message ?: "Unknown error")
        }
    }

    /** Get video base URL by ID */
    private fun getVideoBaseUrl(videoId: Int): String {
        // In real implementation, this would map video ID to actual URL
        // or fetch from API endpoint
        return "$BASE_URL/phim/xem/$videoId"
    }

    /** Data classes for plugin structure */
    data class CategoryItem(
        val title: String,
        val url: String
    )

    data class VideoItem(
        val id: Int,
        val title: String,
        val thumbnail: String?,
        val category: String
    )

    data class VideoResult(
        val videos: List<VideoItem>,
        val count: Int,
        val hasNextPage: Boolean
    )

    data class SubtitleItem(
        val fileUrl: String,
        val language: String,
        val format: String
    )

    data class StreamResult(
        val streamUrl: String?,
        val error: String?
    )
}
