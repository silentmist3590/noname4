package com.lagradost

import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class SubtitleScraper {

    private val openSubtitlesKey = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    private val subdlKey = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private val wyzieKey = "wyzie-nqcqvfbyn1usfhn97uzkidw4rzqmvxwh"

    /**
     * Trả về tối đa 2 phụ đề Việt. Nếu không đủ 2 Việt thì bù bằng tiếng Anh.
     */
    suspend fun fetchSubtitles(videoTitle: String, videoId: Int): List<SubtitleItem> {
        val vi = mutableListOf<SubtitleItem>()
        val en = mutableListOf<SubtitleItem>()

        try { vi.addAll(fetchOpenSubtitles(videoTitle, "vi")) } catch (_: Throwable) {}
        try { en.addAll(fetchOpenSubtitles(videoTitle, "en")) } catch (_: Throwable) {}
        try { vi.addAll(fetchSubDL(videoTitle, "vi")) } catch (_: Throwable) {}
        try { en.addAll(fetchSubDL(videoTitle, "en")) } catch (_: Throwable) {}
        try { vi.addAll(fetchWyzie(videoTitle, "vi")) } catch (_: Throwable) {}
        try { en.addAll(fetchWyzie(videoTitle, "en")) } catch (_: Throwable) {}

        val uniqueVi = vi.distinctBy { it.fileUrl }
        val uniqueEn = en.distinctBy { it.fileUrl }

        val result = mutableListOf<SubtitleItem>()
        result.addAll(uniqueVi.take(2))
        if (result.size < 2) {
            result.addAll(uniqueEn.take(2 - result.size))
        }
        return result
    }

    private suspend fun fetchOpenSubtitles(title: String, lang: String): List<SubtitleItem> {
        val url = "https://api.opensubtitles.com/api/v1/subtitles" +
                "?query=${URLEncoder.encode(title, "UTF-8")}" +
                "&languages=$lang"
        val text = app.get(
            url,
            headers = mapOf(
                "Api-Key" to openSubtitlesKey,
                "User-Agent" to "Motphimss v1.0",
                "Accept" to "application/json"
            )
        ).text

        if (!text.trimStart().startsWith("{")) return emptyList()
        val arr = JSONObject(text).optJSONArray("data") ?: return emptyList()

        val out = mutableListOf<SubtitleItem>()
        for (i in 0 until arr.length()) {
            val attr = arr.optJSONObject(i)?.optJSONObject("attributes") ?: continue
            val files = attr.optJSONArray("files") ?: continue
            if (files.length() == 0) continue
            val fileId = files.optJSONObject(0)?.optInt("file_id") ?: continue
            if (fileId <= 0) continue

            val link = downloadOpenSubtitle(fileId) ?: continue
            out.add(
                SubtitleItem(
                    fileUrl = link,
                    language = if (lang == "vi") "Tiếng Việt" else "English"
                )
            )
        }
        return out
    }

    private suspend fun downloadOpenSubtitle(fileId: Int): String? {
        return try {
            val body = "{\"file_id\": $fileId}"
            val text = app.post(
                "https://api.opensubtitles.com/api/v1/download",
                headers = mapOf(
                    "Api-Key" to openSubtitlesKey,
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "User-Agent" to "Motphimss v1.0"
                ),
                requestBody = body.toRequestBody("application/json".toMediaType())
            ).text
            if (!text.trimStart().startsWith("{")) return null
            JSONObject(text).optString("link", "").takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun fetchSubDL(title: String, lang: String): List<SubtitleItem> {
        val url = "https://api.subdl.com/api/v1/subtitles" +
                "?api_key=$subdlKey" +
                "&film_name=${URLEncoder.encode(title, "UTF-8")}" +
                "&languages=$lang"
        val text = app.get(url).text
        if (!text.trimStart().startsWith("{")) return emptyList()

        val json = JSONObject(text)
        if (!json.optBoolean("status", false)) return emptyList()
        val subs = json.optJSONArray("subtitles") ?: return emptyList()

        val out = mutableListOf<SubtitleItem>()
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val raw = sub.optString("url", "")
            if (raw.isBlank()) continue
            val full = if (raw.startsWith("http")) raw else "https://dl.subdl.com$raw"
            out.add(
                SubtitleItem(
                    fileUrl = full,
                    language = if (lang == "vi") "Tiếng Việt" else "English"
                )
            )
        }
        return out
    }

    private suspend fun fetchWyzie(title: String, lang: String): List<SubtitleItem> {
        val url = "https://sub.wyzie.io/search" +
                "?key=$wyzieKey" +
                "&query=${URLEncoder.encode(title, "UTF-8")}" +
                "&language=$lang"
        val text = app.get(url).text
        if (!text.trimStart().startsWith("[")) return emptyList()

        val arr = JSONArray(text)
        val out = mutableListOf<SubtitleItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val u = obj.optString("url", "")
            if (u.isBlank()) continue
            out.add(
                SubtitleItem(
                    fileUrl = u,
                    language = if (lang == "vi") "Tiếng Việt" else "English"
                )
            )
        }
        return out
    }
}

data class SubtitleItem(
    val fileUrl: String,
    val language: String,
    val format: String = "srt"
)
