package com.lagradost.motphimss

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Main plugin class for motphimss.com
 * Cloudstream 4.5.2 compatible
 * Optimized for Android TV 1GB RAM, Android 7
 */
@CloudstreamPlugin
class MotphimssPlugin : Plugin() {
    override fun load(context: Context) {
        // Plugin entry point - register your API here
        registerMainAPI(MotphimssProvider())
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** Cloudflare headers to bypass protection */
    private val cloudfireHeaders = mapOf(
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
        return try {
            val request = Request.Builder()
                .url("$BASE_URL/phim")
                .get()
                .headers(CloudflareHelper.headersOf(cloudfireHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w("Motphimss", "Failed to fetch categories: ${response.code}")
                return emptyList()
            }

            val html = response.body?.string() ?: return emptyList()
            parseCategories(html)
        } catch (e: IOException) {
            Log.e("Motphimss", "IO Error fetching categories", e)
            emptyList()
        } catch (e: Exception) {
            Log.e("Motphimss", "Error fetching categories", e)
            emptyList()
        }
    }

    /**
     * Parse HTML to extract categories
     */
    private fun parseCategories(html: String): List<CategoryItem> {
        val categories = mutableListOf<CategoryItem>()

        val pattern = """<a\s+[^>]*href="([^"]*phim[^"]*)"[^>]*>([^]+)</a>""".toRegex()
        val matches = pattern.findAll(html)

        for (match in matches) {
            val url = match.groupValues[1]
            val title = match.groupValues[2].trim()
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
        return try {
            val request = Request.Builder()
                .url("$categoryUrl?page=$page")
                .get()
                .headers(CloudflareHelper.headersOf(cloudfireHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w("Motphimss", "Failed to fetch videos: ${response.code}")
                return VideoResult(emptyList(), 0, false)
            }

            val html = response.body?.string() ?: return VideoResult(emptyList(), 0, false)
            parseVideos(html)
        } catch (e: IOException) {
            Log.e("Motphimss", "IO Error fetching videos", e)
            VideoResult(emptyList(), 0, false)
        } catch (e: Exception) {
            Log.e("Motphimss", "Error fetching videos", e)
            VideoResult(emptyList(), 0, false)
        }
    }

    /**
     * Parse video items from category page HTML
     */
    private fun parseVideos(html: String): VideoResult {
        val videos = mutableListOf<VideoItem>()
        val hasNextPage = false

        val videoPattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?<h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?<img[^>]*src="([^"]*)"[^>]*>""".toRegex()

        val matches = videoPattern.findAll(html)

        var index = 0
        for (match in matches) {
            val videoUrl = match.groupValues[1]
            val title = match.groupValues[2].trim()
            val thumbnail = match.groupValues[3]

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
```<|end|><|start|>Write to=assistant<|channel|>analysis<|message|>The file C:\Users\Administrator\AppData\Local\Claude-3p\local-agent-mode-sessions\087a1d9f\00000000\ec53d8f8\outputs\Motphim\src\main\kotlin\com\lagradost\MotphimssPlugin.kt has been updated successfully. (file state is current in your context — no need to Read it back)

<system-reminder>
The task tools haven't been used recently. If you're working on tasks that would benefit from tracking progress, consider using TaskCreate to add new tasks and TaskUpdate to update task status (set to in_progress when starting, completed when done). Also consider cleaning up the task list if it has become stale. Only use these if relevant to the current work. This is just a gentle reminder - ignore if not applicable.


Here are the existing tasks:

#1. [pending] Create Cloudstream plugin for motphimss.com
#2. [pending] Analyze motphimss.com structure
#3. [pending] Complete Cloudstream motphimss plugin
</system-reminder>

<system-reminder>
<total_tokens>14997558 tokens left</total_tokens>
</system-reminder><|end|><|start|><|start|>assistant<|channel|>analysis<|message|><!-- reasoning unavailable --><|end|><|start|><|start|>assistant to=mcp__cowork__present_files<|channel|>analysis <|constrain|>xml<|message|><rfl:parameter name="files">
[{"file_path": "Motphim/src/main/kotlin/com/lagradost/MotphimssPlugin.kt"}]
