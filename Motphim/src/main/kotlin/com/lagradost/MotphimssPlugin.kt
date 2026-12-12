package com.lagradost.motphimss

import com.cloudstream.app.util.Logger
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Request.Builder as RequestBuilder
import okhttp3.Response
import java.util.concurrent.TimeUnit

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

    /** Base URL for motphimss.com */
    private val BASE_URL = "https://motphimss.com"

    /**
     * Fetch categories from motphimss.com
     * Returns list of category names with URLs
     */
    suspend fun fetchCategories(): List<CategoryItem> {
        return tryCatch {
            val request = Request.Builder()
                .url("$BASE_URL/phim")
                .get()
                .headers(Headers.of(cloudflareHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Logger.w("Motphimss", "Failed to fetch categories: ${response.code()}")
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
        val categories = mutableListOf<CategoryItem>()

        val pattern = """<a\s+[^>]*href="([^"]*phim[^"]*)"[^>]*>([^]+)</a>""".toRegex()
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
        return tryCatch {
            val request = Request.Builder()
                .url("$categoryUrl?page=$page")
                .get()
                .headers(Headers.of(cloudflareHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Logger.w("Motphimss", "Failed to fetch videos: ${response.code()}")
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
        val hasNextPage = false

        val videoPattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?<h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?<img[^>]*src="([^"]*)"[^>]*>""".toRegex()

        val matches = videoPattern.matchAll(html)

        var index = 0
        for (match in matches) {
            val videoUrl = match.groupValue(1)
            val title = match.groupValue(2).trim()
            val thumbnail = match.groupValue(3)

            if (videoUrl.isNotEmpty() && title.isNotEmpty()) {
                videos.add(VideoItem(
                    id = index++,
                    title = title,
                    thumbnail = thumbnail,
                    category = "motphimss"
                ))
            }
        }

        return VideoResult(videos, videos.size, hasNextPage)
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
}

/**
 * Extension function for try-catch in suspend functions
 */
fun <T> tryCatch(block: () -> T): T {
    try {
        return block()
    } catch (e: Exception) {
        throw e
    }
}
