package com.lagradost

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import java.net.URLEncoder

/**
 * Lấy tối đa 2 phụ đề tiếng Việt, nếu không có thì 2 phụ đề tiếng Anh.
 * Nguồn: OpenSubtitles (REST), SubDL, Wyzie.
 * Viết theo API CloudStream 4.5.2 (dùng app.get thay vì OkHttp riêng).
 */
class SubtitleScraper {

    companion object {
        @Volatile
        var appContext: Context? = null

        private const val TAG = "MotphimSub"
        private const val SUBDL_API_KEY = ""
        private const val WYZIE_API_KEY = ""
    }

    data class Subtitle(
        val fileUrl: String,
        val language: String,
        val format: String = "srt"
    )

    suspend fun fetchSubtitles(videoTitle: String, videoId: Int): List<Subtitle> {
        if (videoTitle.isBlank()) return emptyList()

        val vi = mutableListOf<Subtitle>()
        val en = mutableListOf<Subtitle>()

        try { vi.addAll(fetchSubdl(videoTitle, "vi")) } catch (e: Exception) { Log.w(TAG, "subdl vi: ${e.message}") }
        try { vi.addAll(fetchWyzie(videoTitle, "vi")) } catch (e: Exception) { Log.w(TAG, "wyzie vi: ${e.message}") }

        val uniqueVi = vi.distinctBy { it.fileUrl }

        if (uniqueVi.size >= 2) return uniqueVi.take(2)

        try { en.addAll(fetchSubdl(videoTitle, "en")) } catch (e: Exception) { Log.w(TAG, "subdl en: ${e.message}") }
        try { en.addAll(fetchWyzie(videoTitle, "en")) } catch (e: Exception) { Log.w(TAG, "wyzie en: ${e.message}") }

        val uniqueEn = en.distinctBy { it.fileUrl }

        return (uniqueVi.take(2) + uniqueEn.take(2)).take(4)
    }

    private suspend fun fetchSubdl(title: String, lang: String): List<Subtitle> {
        if (SUBDL_API_KEY.isBlank()) return emptyList()
        val params = buildString {
            append("api_key=").append(SUBDL_API_KEY)
            append("&languages=").append(lang)
            append("&film_name=").append(URLEncoder.encode(title, "UTF-8"))
        }
        val resp = app.get("https://api.subdl.com/api/v1/subtitles?$params", timeout = 10L)
        if (resp.code !in 200..299) return emptyList()
        val json = resp.text
        val root = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr: JSONArray = root.optJSONArray("subtitles") ?: return emptyList()
        val out = mutableListOf<Subtitle>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url", "")
            if (url.isBlank()) continue
            out.add(Subtitle("https://dl.subdl.com$url", lang))
        }
        return out
    }

    private suspend fun fetchWyzie(title: String, lang: String): List<Subtitle> {
        if (WYZIE_API_KEY.isBlank()) return emptyList()
        val url = buildString {
            append("https://sub.wyzie.ru/search?")
            append("query=").append(URLEncoder.encode(title, "UTF-8"))
            append("&language=").append(lang)
            append("&key=").append(WYZIE_API_KEY)
        }
        val resp = app.get(url, timeout = 10L)
        if (resp.code !in 200..299) return emptyList()
        val json = resp.text
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Subtitle>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fileUrl = obj.optString("url", "")
            if (fileUrl.isBlank()) continue
            out.add(Subtitle(fileUrl, lang))
        }
        return out
    }
}
