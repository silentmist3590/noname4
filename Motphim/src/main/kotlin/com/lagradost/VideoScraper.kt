package com.lagradost.motphimss

import com.cloudstream.app.util.Logger
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Request.Builder as RequestBuilder
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Video scraper for motphimss.com
 */
class VideoScraper {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val BASE_URL = "https://motphimss.com"
    private val cloudfireHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 7.0; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    /** Fetch videos from category */
    suspend fun fetchVideos(categoryUrl: String, page: Int = 1): VideoResult {
        return tryCatch {
            val request = Request.Builder()
                .url("$BASE_URL$categoryUrl?page=$page")
                .get()
                .headers(CloudfireHelper.getHeaders())
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Logger.w("VideoScraper", "Failed: ${response.code()}")
                return VideoResult(emptyList(), 0, false)
            }
            val html = response.body?.string() ?: return VideoResult(emptyList(), 0, false)
            parseVideoPage(html)
        } catch (e: IOException) {
            Logger.e("VideoScraper", "IO Error", e)
            VideoResult(emptyList(), 0, false)
        } catch (e: Exception) {
            Logger.e("VideoScraper", "Error", e)
            VideoResult(emptyList(), 0, false)
        }
    }

    /** Parse video page */
    private fun parseVideoPage(html: String): VideoResult {
        val videos = mutableListOf<VideoItem>()
        val pattern = """<article[^>]*class="[^"]*post[^"]*"[^>]*>.*?<h2[^>]*><a[^>]*href="([^"]*)"[^>]*>([^<]+)</a></h2>.*?<img[^>]*src="([^"]*)"[^>]*>""".toRegex()
        pattern.matchAll(html).forEach { match ->
            val url = match.groupValue(1)
            val title = match.groupValue(2)?.trim() ?: continue
            val thumb = match.groupValue(3)
            if (url.isNotEmpty() && title.isNotEmpty()) {
                videos.add(VideoItem(videos.size, title, thumb, "motphimss"))
            }
        }
        VideoResult(videos, videos.size, false)
    }

    /** Fetch stream URL */
    suspend fun fetchStreamUrl(videoId: Int, quality: String): StreamResult {
        return tryCatch {
            val videoPage = "$BASE_URL/phim/xem/$videoId"
            val request = Request.Builder().url(videoPage).get().headers(CloudfireHelper.getHeaders()).build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return StreamResult(null, "Failed: ${response.code()}")
            val html = response.body?.string() ?: return StreamResult(null, "Empty page")

            val streamUrl = extractStreamUrl(html, quality)
            if (streamUrl.isNotEmpty()) {
                val streamRequest = Request.Builder().url(streamUrl).get()
                    .headers(Headers.of(cloudfireHeaders + mapOf("Referer" to "$BASE_URL/phim/$videoId"))).build()
                val streamResponse = httpClient.newCall(streamRequest).execute()
                if (!streamResponse.isSuccessful) return StreamResult(null, "Failed stream: ${streamResponse.code()}")

                val finalUrl = streamResponse.header("Location")
                if (finalUrl != null) return StreamResult(finalUrl, null)

                val directUrl = streamResponse.body?.string() ?: return StreamResult(null, "Empty response")
                StreamResult(directUrl, null)
            } else {
                StreamResult(null, "No stream for $quality")
            }
        } catch (e: IOException) {
            Logger.e("VideoScraper", "IO Error stream", e)
            StreamResult(null, "IO Error: ${e.message}")
        } catch (e: Exception) {
            Logger.e("VideoScraper", "Error stream", e)
            StreamResult(null, e.message ?: "Unknown")
        }
    }

    /** Extract stream URL */
    private fun extractStreamUrl(html: String, quality: String): String {
        val patterns = listOf(
            """<source[^>]*src="([^"]*)"[^>]*type="video/mp4"""",
            """<video[^>]*src="([^"]*)"[^>]*>,
            """<a[^>]*href="([^"]*quality[^"]*)"[^>]*>[^<]*</a>"""
        )
        for (pattern in patterns) {
            val matcher = pattern.match(html)
            if (matcher.find()) {
                val url = matcher.groupValue(1)
                if (url.isNotEmpty() && !url.contains("javascript:")) return url
            }
        }
        val anySource = """<source[^>]*src="([^"]*)""".toRegex()
        anySource.matchFirst(html)?.let { anySource.groupValue(1) } ?: return ""
    }

    /** Data classes */
    data class VideoItem(var id: Int, var title: String, var thumbnail: String?, var quality: String = "HD", var category: String)
    data class VideoResult(val videos: List<VideoItem>, val count: Int, val hasNextPage: Boolean)
    data class StreamResult(val streamUrl: String?, val error: String?)
}

/** Try-catch extension */
fun <T> tryCatch(block: () -> T): T {
    try { block() } catch(e: Exception) { throw e }
}
