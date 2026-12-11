package com.vrock

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.SubtitleHelper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

object VrockSubtitleFetcher {

    // ⚠️ ĐIỀN API KEY CỦA BẠN
    private const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    // Lấy key miễn phí tại: https://sub.wyzie.io/redeem
    private const val WYZIE_API_KEY = "wyzie-nqcqvfbyn1usfhn97uzkidw4rzqmvxwh"

    private const val MAX_TOTAL = 2 // Tổng số sub tối đa (ưu tiên Việt)
    private const val MAX_DOWNLOAD_ATTEMPTS = 6 // Tránh rate limit OS

    private data class Candidate(
        val lang: String,       // "vi" / "en"
        val source: String,     // "os" / "sdl" / "wyzie"
        val fileId: Int?,       // cho OS
        val directUrl: String?, // cho SDL / Wyzie
        val downloads: Int
    )

    suspend fun fetchSubtitles(
        title: String?,
        year: Int?,
        tmdbId: String?,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        ClipboardLogger.logAndCopy("SUBS-START", "title=$title | year=$year | tmdb=$tmdbId | S${season}E${episode}")

        val candidates = mutableListOf<Candidate>()

        // 1. OpenSubtitles
        if (OPENSUBTITLES_API_KEY.isNotBlank() && !OPENSUBTITLES_API_KEY.startsWith("YOUR_")) {
            candidates.addAll(fetchOpenSubtitles(tmdbId, title, year, season, episode))
        }

        // 2. SubDL
        if (SUBDL_API_KEY.isNotBlank() && !SUBDL_API_KEY.startsWith("YOUR_")) {
            candidates.addAll(fetchSubDL(tmdbId, title, year, season, episode))
        }

        // 3. Wyzie Subs (tổng hợp nhiều nguồn)
        if (WYZIE_API_KEY.isNotBlank() && !WYZIE_API_KEY.startsWith("YOUR_")) {
            candidates.addAll(fetchWyzieSubs(tmdbId, season, episode))
        }

        if (candidates.isEmpty()) {
            ClipboardLogger.logAndCopy("SUBS", "❌ Không có candidate nào từ bất kỳ nguồn nào")
            return
        }

        // Sắp xếp: Việt trước, Anh sau; cùng lang thì ưu tiên nhiều download
        candidates.sortWith(compareBy(
            { if (it.lang == "vi") 0 else 1 },
            { -it.downloads }
        ))
        ClipboardLogger.logAndCopy(
            "SUBS",
            "Top 5: " + candidates.take(5).joinToString(" | ") { "${it.lang}(${it.source},dl=${it.downloads})" }
        )

        // Chọn tối đa MAX_TOTAL, ưu tiên Việt
        val selected = mutableListOf<Pair<String, String>>()
        var osAttempts = 0

        for (c in candidates) {
            if (selected.size >= MAX_TOTAL) break

            val url: String? = when (c.source) {
                "os" -> {
                    if (osAttempts >= MAX_DOWNLOAD_ATTEMPTS) {
                        ClipboardLogger.logAndCopy("SUBS-OS-DL", "⚠ Đã $osAttempts lần, skip")
                        null
                    } else {
                        osAttempts++
                        c.fileId?.let { getOpenSubtitlesDownloadUrl(it) }
                    }
                }
                "sdl", "wyzie" -> c.directUrl
                else -> null
            }
            if (url == null) continue

            selected.add(c.lang to url)
            ClipboardLogger.logAndCopy(
                "SUBS-PICK",
                "✓ ${c.lang} từ ${c.source} (đã chọn ${selected.size}/$MAX_TOTAL)"
            )
        }

        // Emit
        ClipboardLogger.logAndCopy("SUBS", "→ Emit ${selected.size} phụ đề")
        selected.forEach { (lang, url) ->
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

    // ================== OPENSUBTITLES ==================
    private suspend fun fetchOpenSubtitles(
        tmdbId: String?, title: String?, year: Int?, season: Int?, episode: Int?
    ): List<Candidate> {
        val out = mutableListOf<Candidate>()
        try {
            val params = buildString {
                append("languages=vi,en")
                if (!tmdbId.isNullOrBlank()) append("&tmdb_id=$tmdbId")
                else if (!title.isNullOrBlank()) {
                    append("&query=${URLEncoder.encode(title, "UTF-8")}")
                    if (year != null) append("&year=$year")
                }
                if (season != null && episode != null) {
                    append("&season_number=$season&episode_number=$episode")
                }
            }
            val url = "https://api.opensubtitles.com/api/v1/subtitles?$params"
            val resp = app.get(
                url,
                headers = mapOf(
                    "Api-Key" to OPENSUBTITLES_API_KEY,
                    "User-Agent" to "Vrock v1.0",
                    "Accept" to "application/json"
                )
            ).text

            if (!resp.trimStart().startsWith("{")) {
                ClipboardLogger.logAndCopy("SUBS-OS", "✗ Trả HTML: ${resp.take(80)}")
                return out
            }
            val arr = JSONObject(resp).optJSONArray("data") ?: return out
            var vi = 0; var en = 0
            for (i in 0 until arr.length()) {
                val attr = arr.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                val lang = attr.optString("language", "").lowercase()
                if (lang != "vi" && lang != "en") continue
                val files = attr.optJSONArray("files") ?: continue
                if (files.length() == 0) continue
                val fileId = files.optJSONObject(0)?.optInt("file_id") ?: continue
                val downloads = attr.optInt("download_count", 0)
                out.add(Candidate(lang, "os", fileId, null, downloads))
                if (lang == "vi") vi++ else en++
            }
            ClipboardLogger.logAndCopy("SUBS-OS", "→ $vi vi, $en en")
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("SUBS-OS", "✗ ${e.message?.take(100)}")
        }
        return out
    }

    // ================== SUBDL ==================
    private suspend fun fetchSubDL(
        tmdbId: String?, title: String?, year: Int?, season: Int?, episode: Int?
    ): List<Candidate> {
        val out = mutableListOf<Candidate>()
        try {
            val params = buildString {
                append("api_key=$SUBDL_API_KEY")
                append("&languages=vi,en")
                if (!tmdbId.isNullOrBlank()) append("&tmdb_id=$tmdbId")
                else if (!title.isNullOrBlank()) {
                    append("&film_name=${URLEncoder.encode(title, "UTF-8")}")
                    if (year != null) append("&year=$year")
                }
                if (season != null && episode != null) {
                    append("&type=tv&season_number=$season&episode_number=$episode")
                } else append("&type=movie")
            }
            val url = "https://api.subdl.com/api/v1/subtitles?$params"
            val resp = app.get(url).text

            if (!resp.trimStart().startsWith("{")) {
                ClipboardLogger.logAndCopy("SUBS-SDL", "✗ Trả HTML: ${resp.take(80)}")
                return out
            }
            val json = JSONObject(resp)
            if (!json.optBoolean("status", false)) {
                ClipboardLogger.logAndCopy("SUBS-SDL", "✗ status=false")
                return out
            }
            val subs = json.optJSONArray("subtitles") ?: return out
            var vi = 0; var en = 0
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val lang = sub.optString("lang", sub.optString("language", "")).lowercase()
                if (lang != "vi" && lang != "en") continue
                val rawUrl = sub.optString("url", "")
                if (rawUrl.isBlank()) continue
                val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "https://dl.subdl.com$rawUrl"
                out.add(Candidate(lang, "sdl", null, fullUrl, 0))
                if (lang == "vi") vi++ else en++
            }
            ClipboardLogger.logAndCopy("SUBS-SDL", "→ $vi vi, $en en")
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("SUBS-SDL", "✗ ${e.message?.take(100)}")
        }
        return out
    }

    // ================== WYZIE SUBS ==================
    private suspend fun fetchWyzieSubs(
        tmdbId: String?, season: Int?, episode: Int?
    ): List<Candidate> {
        val out = mutableListOf<Candidate>()
        if (tmdbId.isNullOrBlank()) {
            ClipboardLogger.logAndCopy("SUBS-WYZIE", "✗ Cần tmdbId để tìm")
            return out
        }
        try {
            val params = buildString {
                append("key=$WYZIE_API_KEY")
                append("&id=$tmdbId")
                append("&language=vi,en")
                if (season != null && episode != null) {
                    append("&season=$season&episode=$episode")
                }
            }
            val url = "https://sub.wyzie.io/search?$params"
            ClipboardLogger.logAndCopy("SUBS-WYZIE", "GET $url")

            val resp = app.get(url).text
            if (!resp.trimStart().startsWith("[")) {
                ClipboardLogger.logAndCopy("SUBS-WYZIE", "✗ Trả về không phải JSON array: ${resp.take(100)}")
                return out
            }
            val arr = JSONArray(resp)
            var vi = 0; var en = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lang = obj.optString("language", "").lowercase()
                if (lang != "vi" && lang != "en") continue
                val directUrl = obj.optString("url", "")
                if (directUrl.isBlank()) continue
                val downloads = obj.optInt("downloadCount", 0)
                out.add(Candidate(lang, "wyzie", null, directUrl, downloads))
                if (lang == "vi") vi++ else en++
            }
            ClipboardLogger.logAndCopy("SUBS-WYZIE", "→ $vi vi, $en en")
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("SUBS-WYZIE", "✗ ${e.message?.take(100)}")
        }
        return out
    }

    // ================== DOWNLOAD OS ==================
    private suspend fun getOpenSubtitlesDownloadUrl(fileId: Int): String? {
        return try {
            val body = """{"file_id": $fileId}"""
            val resp = app.post(
                "https://api.opensubtitles.com/api/v1/download",
                headers = mapOf(
                    "Api-Key" to OPENSUBTITLES_API_KEY,
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "User-Agent" to "Vrock v1.0"
                ),
                requestBody = body.toRequestBody("application/json".toMediaType())
            ).text

            if (!resp.trimStart().startsWith("{")) {
                ClipboardLogger.logAndCopy("SUBS-OS-DL", "✗ Không phải JSON: ${resp.take(80)}")
                return null
            }
            val json = JSONObject(resp)
            val link = json.optString("link", "")
            if (link.isBlank()) {
                val msg = json.optString("message", json.optString("error", ""))
                ClipboardLogger.logAndCopy("SUBS-OS-DL", "✗ Không có link. msg=$msg")
                return null
            }
            link
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("SUBS-OS-DL", "✗ ${e.message?.take(80)}")
            null
        }
    }
}
