package com.example.cloudstream.plugin.motphimss

import com.cloudstream.app.util.Logger
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeOutException

/**
 * Video scraper for motphimss.com
 * Fetches videos from categories with quality selection
 * Optimized for Android TV 1GB RAM, Android 7
 */
class VideoScraper {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val newRequest = request.newBuilder()
                .headers(Headers.of(CloudflareHelper.getHeaders()))
                .build()
            chain.proceed(newRequest)
        }
        .build()

    /** Base URL for motphimss */
    private val BASE_URL = "https://motphimss.com"

    /** Fetch videos from a category with pagination support */
    suspend fun fetchVideos(categoryUrl: String, page: Int = 1): VideoResult {
        try {
            val request = Request.Builder()
                .url("$BASE_URL$categoryUrl?page=$page")
                .get()
                .headers(Headers.of(CloudflareHelper.getHeaders()))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Logger.w("VideoScraper", "Failed to fetch videos page $page: ${response.code}")
                return VideoResult(emptyList(), 0, false)
            }

            val html = response.body?.string() ?: return VideoResult(emptyList(), 0, false)
            return parseVideoPage(html)
        } catch (e: IOException) {
            Logger.e("VideoScraper", "IO Error fetching videos", e)
            return VideoResult(emptyList(), 0, false)
        } catch (e: Exception) {
            Logger.e("VideoScraper", "Error fetching videos", e)
            return VideoResult(emptyList(), 0, false)
        }
    }

    /** Parse video page HTML and extract video items */
    private fun parseVideoPage(html: String): VideoResult {
        val videos = mutableListOf<VideoItem>()
        val hasNextPage = StringBuilder()

        // Pattern to find video items in the grid/list
        // Adjust based on actual motphimss.com structure
        val videoPattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?
                            <h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?
                            <img[^>]*src="([^"]*)"[^>]*>.*?
                            <div[^>]*class="[^"]*quality[^"]*"[^>]*>([^<]+)</div>
                        """.toRegex(VALUE_FLAGS.MULTILINE)

        val matches = videoPattern.matchAll(html)

        var index = 0
        for (match in matches) {
            val videoUrl = match.groupValue(1)
            val title = match.groupValue(2)?.trim() ?: continue
            val thumbnail = match.groupValue(3)
            val quality = match.groupValue(4)?.trim() ?: "HD"

            if (videoUrl.isNotEmpty() && title.isNotEmpty()) {
                videos.add(VideoItem(
                    id = index++, // Simple ID generation
                    title = title,
                    thumbnail = thumbnail,
                    quality = quality,
                    category = "motphimss"
                ))
            }
        }

        // Check for next page link
        if (html.contains("next") || html.contains("page-numbers") || html.contains("load-more")) {
            hasNextPage.append("true")
        }

        return VideoResult(videos, videos.size, hasNextPage.toString().toBoolean())
    }

    /** Fetch stream URL for a specific video and quality */
    suspend fun fetchStreamUrl(videoId: Int, quality: String): StreamResult {
        try {
            // First, get the video page to find the stream URL
            val videoPageUrl = "$BASE_URL/phim/xem/$videoId"
            val request = Request.Builder()
                .url(videoPageUrl)
                .get()
                .headers(Headers.of(CloudflareHelper.getHeaders()))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                return StreamResult(null, "Failed to fetch video page: ${response.code}")
            }

            val html = response.body?.string() ?: return StreamResult(null, "Empty video page")

            // Extract stream URL from the video page
            val streamUrl = extractStreamUrl(html, quality)

            if (streamUrl.isNotEmpty()) {
                // Follow any redirects or return direct URL
                val streamRequest = Request.Builder()
                    .url(streamUrl)
                    .get()
                    .headers(Headers.of(
                        CloudflareHelper.getHeaders() + mapOf(
                            "Referer" to "$BASE_URL/phim/$videoId"
                        )
                    ))
                    .build()

                val streamResponse = httpClient.newCall(streamRequest).execute()
                if (!streamResponse.isSuccessful) {
                    return StreamResult(null, "Failed to fetch stream: ${streamResponse.code}")
                }

                val finalUrl = streamResponse.header("Location")
                if (finalUrl != null) {
                    return StreamResult(finalUrl, null)
                }

                val directUrl = streamResponse.body?.string() ?: return StreamResult(null, "Empty stream response")
                return StreamResult(directUrl, null)
            } else {
                return StreamResult(null, "Cannot extract stream URL for quality: $quality")
            }
        } catch (e: IOException) {
            Logger.e("VideoScraper", "IO Error fetching stream URL", e)
            return StreamResult(null, "IO Error: ${e.message}")
        } catch (e: Exception) {
            Logger.e("VideoScraper", "Error fetching stream URL", e)
            return StreamResult(null, e.message ?: "Unknown error")
        }
    }

    /** Extract stream URL from video page HTML */
    private fun extractStreamUrl(html: String, quality: String): String {
        // Look for video sources in HTML5 video tags
        // Pattern depends on motphimss.com's actual implementation
        val patterns = listOf(
            """<source[^>]*src="([^"]*)"[^>]*type="video/mp4"""",
            """<video[^>]*src="([^"]*)"[^>]*>",
            """<a[^>]*href="([^"]*[^"]*$quality[^"]*)"[^>]*>[^<]*</a>"""
        )

        for (pattern in patterns) {
            val matcher = pattern.match(html)
            if (matcher.find()) {
                val url = matcher.groupValue(1)
                if (url.isNotEmpty() && !url.contains("javascript:")) {
                    return url
                }
            }
        }

        // fallback: look for any video source
        val anySourcePattern = """<source[^>]*src="([^"]*)""".toRegex()
        val anyMatch = anySourcePattern.matchFirst(html)
        return if (anyMatch.find()) anyMatch.groupValue(1) else ""
    }

    /** Data classes */
    data class VideoItem(
        var id: Int,
        var title: String,
        var thumbnail: String?,
        var quality: String = "HD",
        var category: String
    )

    data class VideoResult(
        val videos: List<VideoItem>,
        val count: Int,
        val hasNextPage: Boolean
    )

    data class StreamResult(
        val streamUrl: String?,
        val error: String?
    )
