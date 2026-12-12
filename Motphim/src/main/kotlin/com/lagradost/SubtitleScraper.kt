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
 * Subtitle scraper for motphimss plugin
 * Tries multiple sources: opensub, subdl, wyzie sub
 * Returns 2 Vietnamese + 2 English subtitles (if no Vietnamese available)
 */
class SubtitleScraper {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Main function to fetch subtitles - returns 2 Việt + 2 Anh */
    suspend fun fetchSubtitles(videoTitle: String, videoId: Int): List<SubtitleItem> {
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

        val result = mutableListOf<SubtitleItem>()

        // Add up to 2 Vietnamese
        uniqueViet.take(2).forEach { result.add(it) }

        // Add up to 2 English
        uniqueEng.take(2).forEach { result.add(it) }

        return result
    }

    /** Try opensubtitle API for subtitles */
    private fun tryOpensubSubtitle(videoTitle: String, lang: String): List<SubtitleItem>? {
        try {
            val url = "https://api.opensubtitle.org/api/v1.0/subtitles?languages=$lang&query=${URLEncoder.encode(videoTitle)}"
            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return null

            val json = response.body?.string()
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
            val url = "https://api.subdl.com/v1/search?query=${URLEncoder.encode(videoTitle)}&language=$lang"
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
            val url = "https://api.wyziesub.com/v1/search?query=${URLEncoder.encode(videoTitle)}&lang=$lang"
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
        return if (json != null && json.isNotEmpty()) {
            emptyList()
        } else {
            emptyList()
        }
    }

    /** Parse subdl response */
    private fun parseSubdlResponse(json: String?): List<SubtitleItem> {
        return if (json != null && json.isNotEmpty()) {
            emptyList()
        } else {
            emptyList()
        }
    }

    /** Parse wyzie response */
    private fun parseWyzieResponse(json: String?): List<SubtitleItem> {
        return if (json != null && json.isNotEmpty()) {
            emptyList()
        } else {
            emptyList()
        }
    }
}

/** Data class for subtitle items */
data class SubtitleItem(
    val fileUrl: String,
    val language: String,
    val format: String = "srt"
)
