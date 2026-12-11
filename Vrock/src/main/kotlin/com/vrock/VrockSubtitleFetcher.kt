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

    // ⚠️ BẮT BUỘC ĐIỀN API KEY
    private const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6" // <-- Thay key của bạn
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"                 // <-- Thay key của bạn

    private const val LANGUAGES = "vi,en"
    private const val MAX_VI = 2
    private const val MAX_EN = 1

    suspend fun fetchSubtitles(
        title: String?,
        year: Int?,
        tmdbId: String?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        ClipboardLogger.logAndCopy("SUBS-START", "title=$title | year=$year | tmdbId=$tmdbId")

        val osKeyMissing = OPENSUBTITLES_API_KEY.startsWith("YOUR_") || OPENSUBTITLES_API_KEY.isBlank()
        val sdlKeyMissing = SUBDL_API_KEY.startsWith("YOUR_") || SUBDL_API_KEY.isBlank()
        
        if (osKeyMissing && sdlKeyMissing) {
            ClipboardLogger.logAndCopy("SUBS-ERR", "❌ CHƯA ĐIỀN API KEY — sửa OPENSUBTITLES_API_KEY / SUBDL_API_KEY")
            return
        }
        if (title.isNullOrBlank() && tmdbId.isNullOrBlank()) {
            ClipboardLogger.logAndCopy("SUBS-ERR", "Không có title và cũng không có tmdbId")
            return
        }

        val collected = mutableListOf<Pair<String, String>>()
        var viCount = 0
        var enCount = 0

        // ================== OPENSUBTITLES ==================
        if (!osKeyMissing) {
            try {
                val params = buildString {
                    append("languages=$LANGUAGES")
                    if (!tmdbId.isNullOrBlank()) {
                        append("&tmdb_id=$tmdbId")
                    } else if (!title.isNullOrBlank()) {
                        append("&query=${URLEncoder.encode(title, "UTF-8")}")
                        if (year != null) append("&year=$year")
                    }
                }
                val url = "https://api.opensubtitles.com/api/v1/subtitles?$params"
                ClipboardLogger.logAndCopy("SUBS-OS", "GET $url")

                val response = app.get(
                    url,
                    headers = mapOf(
                        "Api-Key" to OPENSUBTITLES_API_KEY,
                        "User-Agent" to "Vrock v1.0",
                        "Accept" to "application/json"
                    )
                ).text
                ClipboardLogger.logAndCopy("SUBS-OS", "resp=${response.take(200)}")

                val dataArray = JSONObject(response).optJSONArray("data")
                if (dataArray == null) {
                    ClipboardLogger.logAndCopy("SUBS-OS", "✗ Không có mảng 'data' (response lỗi?)")
                } else {
                    ClipboardLogger.logAndCopy("SUBS-OS", "found ${dataArray.length()} results")
                    for (i in 0 until dataArray.length()) {
                        if (viCount >= MAX_VI && enCount >= MAX_EN) break
                        val subObj = dataArray.optJSONObject(i) ?: continue
                        val attributes = subObj.optJSONObject("attributes") ?: continue
                        val lang = attributes.optString("language", "").lowercase()
                        if (lang != "vi" && lang != "en") continue
                        if (lang == "vi" && viCount >= MAX_VI) continue
                        if (lang == "en" && enCount >= MAX_EN) continue

                        val files = attributes.optJSONArray("files") ?: continue
                        if (files.length() == 0) continue
                        val fileId = files.optJSONObject(0)?.optInt("file_id") ?: continue

                        val downloadUrl = getOpenSubtitlesDownloadUrl(fileId)
                        if (downloadUrl == null) {
                            ClipboardLogger.logAndCopy("SUBS-OS", "✗ download fail fileId=$fileId")
                            continue
                        }
                        collected.add(lang to downloadUrl)
                        if (lang == "vi") viCount++ else enCount++
                        ClipboardLogger.logAndCopy("SUBS-OS", "✓ $lang (tổng=${collected.size})")
                    }
                }
            } catch (e: Exception) {
                ClipboardLogger.logAndCopy("SUBS-OS", "✗ Exception: ${e.message?.take(100)}")
            }
        }

        // ================== SUBDL ==================
        if (!sdlKeyMissing) {
            try {
                val params = buildString {
                    append("api_key=$SUBDL_API_KEY")
                    append("&languages=$LANGUAGES")
                    if (!tmdbId.isNullOrBlank()) {
                        append("&tmdb_id=$tmdbId")
                    } else if (!title.isNullOrBlank()) {
                        append("&film_name=${URLEncoder.encode(title, "UTF-8")}")
                        if (year != null) append("&year=$year")
                    }
                }
                val url = "https://api.subdl.com/api/v1/subtitles?$params"
                ClipboardLogger.logAndCopy("SUBS-SDL", "GET $url")

                val response = app.get(url).text
                ClipboardLogger.logAndCopy("SUBS-SDL", "resp=${response.take(200)}")
                val json = JSONObject(response)

                if (!json.optBoolean("status", false)) {
                    ClipboardLogger.logAndCopy("SUBS-SDL", "✗ status=false (key sai hoặc hết quota)")
                } else {
                    val subtitles = json.optJSONArray("subtitles")
                    if (subtitles == null) {
                        ClipboardLogger.logAndCopy("SUBS-SDL", "✗ Không có mảng 'subtitles'")
                    } else {
                        ClipboardLogger.logAndCopy("SUBS-SDL", "found ${subtitles.length()} results")
                        for (i in 0 until subtitles.length()) {
                            if (viCount >= MAX_VI && enCount >= MAX_EN) break
                            val sub = subtitles.optJSONObject(i) ?: continue
                            val lang = sub.optString("language", "").lowercase()
                            if (lang != "vi" && lang != "en") continue
                            if (lang == "vi" && viCount >= MAX_VI) continue
                            if (lang == "en" && enCount >= MAX_EN) continue

                            val urlPath = sub.optString("url", "")
                            if (urlPath.isBlank()) continue
                            val downloadUrl = "https://dl.subdl.com$urlPath"
                            collected.add(lang to downloadUrl)
                            if (lang == "vi") viCount++ else enCount++
                            ClipboardLogger.logAndCopy("SUBS-SDL", "✓ $lang (tổng=${collected.size})")
                        }
                    }
                }
            } catch (e: Exception) {
                ClipboardLogger.logAndCopy("SUBS-SDL", "✗ Exception: ${e.message?.take(100)}")
            }
        }

        val sorted = collected.sortedBy { if (it.first == "vi") 0 else 1 }
        ClipboardLogger.logAndCopy("SUBS", "→ Emit ${sorted.size} phụ đề")

        sorted.forEach { (lang, url) ->
            try {
                subtitleCallback.invoke(
                    newSubtitleFile(
                        SubtitleHelper.fromTwoLettersToLanguage(lang) ?: lang,
                        url
                    )
                )
                ClipboardLogger.logAndCopy("SUBS-EMIT", "✓ $lang")
            } catch (e: Exception) {
                ClipboardLogger.logAndCopy("SUBS-EMIT", "✗ $lang: ${e.message?.take(60)}")
            }
        }
    }

    private suspend fun getOpenSubtitlesDownloadUrl(fileId: Int): String? {
        return try {
            val body = """{"file_id": $fileId}"""
            val response = app.post(
                "https://api.opensubtitles.com/api/v1/download",
                headers = mapOf(
                    "Api-Key" to OPENSUBTITLES_API_KEY,
                    "Content-Type" to "application/json",
                    "User-Agent" to "Vrock v1.0"
                ),
                requestBody = body.toRequestBody("application/json".toMediaType())
            ).text
            JSONObject(response).optString("link", null)
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("SUBS-OS-DL", "✗ ${e.message?.take(60)}")
            null
        }
    }
}
