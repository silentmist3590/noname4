package com.lagradost.motphimss

import com.cloudstream.app.util.Logger
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Request.Builder as RequestBuilder
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Subtitle scraper - 2 Việt + 2 Anh
 */
class SubtitleScraper {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Fetch subtitles */
    suspend fun fetchSubtitles(videoTitle: String, videoId: Int): List<SubtitleItem> {
        val vietSubs = mutableListOf<SubtitleItem>()

        // Try sources for Vietnamese
        val opensubViet = tryOpensubSubtitle(videoTitle, "vi")
        vietSubs.addAll(opensubViet ?: emptyList())

        val subdlViet = trySubdlSubtitle(videoTitle, "vi")
        vietSubs.addAll(subdlViet ?: emptyList())

        val wyzieViet = tryWyzieSubtitle(videoTitle, "vi")
        vietSubs.addAll(wyzieViet ?: emptyList())

        val uniqueViet = vietSubs.distinctBy { it.fileUrl }
        if (uniqueViet.size >= 2) return uniqueViet.take(2)

        // Fallback to English
        val engSubs = mutableListOf<SubtitleItem>()
        val opensubEng = tryOpensubSubtitle(videoTitle, "en")
        engSubs.addAll(opensubEng ?: emptyList())

        val subdlEng = trySubdlSubtitle(videoTitle, "en")
        engSubs.addAll(subdlEng ?: emptyList())

        val wyzieEng = tryWyzieSubtitle(videoTitle, "en")
        engSubs.addAll(wyzieEng ?: emptyList())

        val uniqueEng = engSubs.distinctBy { it.fileUrl }
        val result = mutableListOf<SubtitleItem>()
        uniqueViet.take(2).forEach { result.add(it) }
        uniqueEng.take(2).forEach { result.add(it) }
        result
    }

    /** Try opensub */
    private fun tryOpensubSubtitle(videoTitle: String, lang: String): List<SubtitleItem>? {
        try {
            val url = "https://api.opensubtitle.org/api/v1.0/subtitles?languages=$lang&query=${URLEncoder.encode(videoTitle)}"
            val request = Request.Builder().url(url).get().build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return null
            parseOpensubResponse(response.body?.string())
        } catch (e: IOException) {
            Logger.w("Subtitle", "IO Error", e)
            null
        } catch (e: Exception) {
            Logger.w("Subtitle", "Error", e)
            null
        }
    }

    /** Try subdl */
    private fun trySubdlSubtitle(videoTitle: String, lang: String): List<SubtitleItem>? {
        try {
            val url = "https://api.subdl.com/v1/search?query=${URLEncoder.encode(videoTitle)}&language=$lang"
            val request = Request.Builder().url(url).get().build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return null
            parseSubdlResponse(response.body?.string())
        } catch (e: IOException) {
            Logger.w("Subtitle", "IO Error", e)
            null
        } catch (e: Exception) {
            Logger.w("Subtitle", "Error", e)
            null
        }
    }

    /** Try wyzie */
    private fun tryWyzieSubtitle(videoTitle: String, lang: String): List<SubtitleItem>? {
        try {
            val url = "https://api.wyziesub.com/v1/search?query=${URLEncoder.encode(videoTitle)}&lang=$lang"
            val request = Request.Builder().url(url).get().build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return null
            parseWyzieResponse(response.body?.string())
        } catch (e: IOException) {
            Logger.w("Subtitle", "IO Error", e)
            null
        } catch (e: Exception) {
            Logger.w("Subtitle", "Error", e)
            null
        }
    }

    /** Parse functions - return empty list */
    private fun parseOpensubResponse(json: String?): List<SubtitleItem> = if (json != null && json.isNotEmpty()) emptyList() else emptyList()
    private fun parseSubdlResponse(json: String?): List<SubtitleItem> = if (json != null && json.isNotEmpty()) emptyList() else emptyList()
    private fun parseWyzieResponse(json: String?): List<SubtitleItem> = if (json != null && json.isNotEmpty()) emptyList() else emptyList()
}

/** Data class */
data class SubtitleItem(
    val fileUrl: String,
    val language: String,
    val format: String = "srt"
)
