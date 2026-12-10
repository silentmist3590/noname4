package com.vrock

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.SubtitleHelper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

object VrockSubtitleFetcher {

    private const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val LANGUAGES = "vi,en"
    private const val MAX_VI = 2
    private const val MAX_EN = 1

    suspend fun fetchSubtitles(
        title: String?,
        year: Int?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (title.isNullOrBlank()) return
        val collected = mutableListOf<Pair<String, String>>()
        var viCount = 0
        var enCount = 0

        // OpenSubtitles
        try {
            val query = URLEncoder.encode(title, "UTF-8")
            val url = "https://api.opensubtitles.com/api/v1/subtitles?query=$query&languages=$LANGUAGES"
            val response = app.get(
                url,
                headers = mapOf(
                    "Api-Key" to OPENSUBTITLES_API_KEY,
                    "User-Agent" to "Vrock v1.0"
                )
            ).text
            val dataArray = JSONObject(response).optJSONArray("data")
            if (dataArray != null) {
                for (i in 0 until dataArray.length()) {
                    if (viCount >= MAX_VI && enCount >= MAX_EN) break
                    val subObj = dataArray.optJSONObject(i) ?: continue
                    val attributes = subObj.optJSONObject("attributes") ?: continue
                    val files = attributes.optJSONArray("files") ?: continue
                    if (files.length() == 0) continue
                    val lang = attributes.optString("language", "en")
                    if (lang == "vi" && viCount >= MAX_VI) continue
                    if (lang == "en" && enCount >= MAX_EN) continue
                    if (lang != "vi" && lang != "en") continue
                    val fileId = files.optJSONObject(0)?.optInt("file_id") ?: continue
                    val downloadUrl = getOpenSubtitlesDownloadUrl(fileId) ?: continue
                    collected.add(lang to downloadUrl)
                    if (lang == "vi") viCount++ else enCount++
                }
            }
        } catch (_: Exception) {}

        // SubDL
        try {
            val query = URLEncoder.encode(title, "UTF-8")
            val url = "https://api.subdl.com/api/v1/subtitles?api_key=$SUBDL_API_KEY&film_name=$query&languages=$LANGUAGES"
            val response = app.get(url).text
            val json = JSONObject(response)
            if (json.optBoolean("status", false)) {
                val subtitles = json.optJSONArray("subtitles")
                if (subtitles != null) {
                    for (i in 0 until subtitles.length()) {
                        if (viCount >= MAX_VI && enCount >= MAX_EN) break
                        val sub = subtitles.optJSONObject(i) ?: continue
                        val lang = sub.optString("language", "en")
                        if (lang == "vi" && viCount >= MAX_VI) continue
                        if (lang == "en" && enCount >= MAX_EN) continue
                        if (lang != "vi" && lang != "en") continue
                        val urlPath = sub.optString("url", "")
                        if (urlPath.isBlank()) continue
                        val downloadUrl = "https://dl.subdl.com$urlPath"
                        collected.add(lang to downloadUrl)
                        if (lang == "vi") viCount++ else enCount++
                    }
                }
            }
        } catch (_: Exception) {}

        collected.sortedBy { if (it.first == "vi") 0 else 1 }
            .forEach { (lang, url) ->
                subtitleCallback.invoke(
                    newSubtitleFile(
                        SubtitleHelper.fromTwoLettersToLanguage(lang) ?: lang,
                        url
                    )
                )
            }
    }

    private suspend fun getOpenSubtitlesDownloadUrl(fileId: Int): String? {
        return try {
            val body = """{"file_id": $fileId}"""
            val response = app.post(
                "https://api.opensubtitles.com/api/v1/download",
                headers = mapOf(
                    "Api-Key" to OPENSUBTITLES_API_KEY,
                    "Content-Type" to "application/json"
                ),
                requestBody = body.toRequestBody("application/json".toMediaType())
            ).text
            JSONObject(response).optString("link", null)
        } catch (_: Exception) { null }
    }
}
