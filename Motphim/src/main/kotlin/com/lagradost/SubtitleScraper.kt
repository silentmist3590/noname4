package com.lagradost

import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

data class SubtitleItem(
    val fileUrl: String,
    val language: String,
    val format: String = "srt"
)

object SubtitleScraper {

    private const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"

    suspend fun fetchSubtitles(title: String): List<SubtitleItem> {
        val vi = mutableListOf<SubtitleItem>()
        val en = mutableListOf<SubtitleItem>()

        try {
            vi.addAll(fetchOpenSubtitles(title, "vi"))
            en.addAll(fetchOpenSubtitles(title, "en"))
        } catch (_: Throwable) {}

        try {
            vi.addAll(fetchSubDL(title, "vi"))
            en.addAll(fetchSubDL(title, "en"))
        } catch (_: Throwable) {}

        val uniqueVi = vi.distinctBy { it.fileUrl }
        val uniqueEn = en.distinctBy { it.fileUrl }

        return if (uniqueVi.isNotEmpty()) {
            uniqueVi.take(2) + uniqueEn.take(2)
        } else {
            uniqueEn.take(2)
        }
    }

    private suspend fun fetchOpenSubtitles(title: String, lang: String): List<SubtitleItem> {
        val q = URLEncoder.encode(title, "UTF-8")
        val url = "https://api.opensubtitles.com/api/v1/subtitles?query=$q&languages=$lang"
        val resp = app.get(
            url = url,
            headers = mapOf(
                "Api-Key" to OPENSUBTITLES_API_KEY,
                "User-Agent" to "Motphimss v1.0",
                "Accept" to "application/json"
            ),
            timeout = 10L
        ).text

        if (!resp.trimStart().startsWith("{")) return emptyList()

        val out = mutableListOf<SubtitleItem>()
        val data = JSONObject(resp).optJSONArray("data") ?: return emptyList()
        for (i in 0 until data.length()) {
            val attr = data.optJSONObject(i)?.optJSONObject("attributes") ?: continue
            val files = attr.optJSONArray("files") ?: continue
            if (files.length() == 0) continue
            val fileId = files.optJSONObject(0)?.optInt("file_id") ?: continue

            try {
                val body = """{"file_id": $fileId}"""
                val dl = app.post(
                    url = "https://api.opensubtitles.com/api/v1/download",
                    headers = mapOf(
                        "Api-Key" to OPENSUBTITLES_API_KEY,
                        "Content-Type" to "application/json",
                        "User-Agent" to "Motphimss v1.0"
                    ),
                    requestBody = body.toRequestBody("application/json".toMediaType()),
                    timeout = 10L
                ).text
                val link = JSONObject(dl).optString("link", "")
                if (link.isNotBlank()) {
                    out.add(SubtitleItem(link, lang))
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    private suspend fun fetchSubDL(title: String, lang: String): List<SubtitleItem> {
        val q = URLEncoder.encode(title, "UTF-8")
        val url = "https://api.subdl.com/api/v1/subtitles?api_key=$SUBDL_API_KEY&film_name=$q&languages=$lang"
        val resp = app.get(url = url, timeout = 10L).text
        if (!resp.trimStart().startsWith("{")) return emptyList()

        val json = JSONObject(resp)
        if (!json.optBoolean("status", false)) return emptyList()
        val subs = json.optJSONArray("subtitles") ?: return emptyList()

        val out = mutableListOf<SubtitleItem>()
        for (i in 0 until subs.length()) {
            val sub = subs.optJSONObject(i) ?: continue
            val rawUrl = sub.optString("url", "")
            if (rawUrl.isBlank()) continue
            val full = if (rawUrl.startsWith("http")) rawUrl else "https://dl.subdl.com$rawUrl"
            out.add(SubtitleItem(full, lang))
        }
        return out
    }
}
