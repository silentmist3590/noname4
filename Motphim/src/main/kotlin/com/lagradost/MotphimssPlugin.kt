package com.lagradost.motphimss

import com.cloudstream.app.util.Logger
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Request.Builder as RequestBuilder
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Main plugin class for motphimss.com
 */
class MotphimssPlugin {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val BASE_URL = "https://motphimss.com"
    private val cloudfireHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 7.0; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "https://motphimss.com/",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    /** Fetch categories */
    suspend fun fetchCategories(): List<CategoryItem> {
        return tryCatch {
            val request = Request.Builder()
                .url("$BASE_URL/phim")
                .get()
                .headers(Headers.of(cloudfireHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Logger.w("Motphimss", "Failed: ${response.code()}")
                return emptyList()
            }
            val html = response.body?.string() ?: return emptyList()
            parseCategories(html)
        } catch (e: IOException) {
            Logger.e("Motphimss", "IO Error", e)
            emptyList()
        } catch (e: Exception) {
            Logger.e("Motphimss", "Error", e)
            emptyList()
        }
    }

    /** Parse categories */
    private fun parseCategories(html: String): List<CategoryItem> {
        val categories = mutableListOf<CategoryItem>()
        val pattern = """<a\s+[^>]*href="([^"]*phim[^"]*)"[^>]*>([^]+)</a>""".toRegex()
        pattern.findAll(html).forEach { match ->
            val url = match.groupValue(1)
            val title = match.groupValue(2).trim()
            if (url.isNotEmpty() && title.isNotEmpty() && !title.contains("Skip")) {
                categories.add(CategoryItem(title, "$BASE_URL$url"))
            }
        }
        categories
    }

    /** Fetch videos */
    suspend fun fetchVideos(categoryUrl: String, page: Int = 1): VideoResult {
        return tryCatch {
            val request = Request.Builder()
                .url("$categoryUrl?page=$page")
                .get()
                .headers(Headers.of(cloudfireHeaders))
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Logger.w("Motphimss", "Failed videos: ${response.code()}")
                return VideoResult(emptyList(), 0, false)
            }
            val html = response.body?.string() ?: return VideoResult(emptyList(), 0, false)
            parseVideos(html)
        } catch (e: IOException) {
            Logger.e("Motphimss", "IO Error videos", e)
            VideoResult(emptyList(), 0, false)
        } catch (e: Exception) {
            Logger.e("Motphimss", "Error videos", e)
            VideoResult(emptyList(), 0, false)
        }
    }

    /** Parse videos */
    private fun parseVideos(html: String): VideoResult {
        val videos = mutableListOf<VideoItem>()
        val pattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?<h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?<img[^>]*src="([^"]*)"[^>]*>""".toRegex()
        pattern.matchAll(html).forEach { match ->
            val url = match.groupValue(1)
            val title = match.groupValue(2).trim()
            val thumb = match.groupValue(3)
            if (url.isNotEmpty() && title.isNotEmpty()) {
                videos.add(VideoItem(index++, title, thumb, "motphimss"))
            }
        }
        VideoResult(videos, videos.size, false)
    }

    /** Data classes */
    data class CategoryItem(val title: String, val url: String)
    data class VideoItem(val id: Int, val title: String, val thumbnail: String?, val category: String)
    data class VideoResult(val videos: List<VideoItem>, val count: Int, val hasNextPage: Boolean)
}

/** Try-catch extension */
fun <T> tryCatch(block: () -> T): T {
    try { block() } catch(e: Exception) { throw e }
}
