package com.vrock

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.SubtitleHelper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object VrockSubtitleFetcher {

    private const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val WYZIE_API_KEY = "wyzie-nqcqvfbyn1usfhn97uzkidw4rzqmvxwh"

    private const val MAX_TOTAL = 2
    private const val MAX_DOWNLOAD_ATTEMPTS = 6
    private const val MAX_SUB_BYTES = 3 * 1024 * 1024

    private val subSeq = java.util.concurrent.atomic.AtomicInteger(0)

    private data class Candidate(
        val lang: String,
        val source: String,
        val fileId: Int?,     // cho OS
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
            try { candidates.addAll(fetchOpenSubtitles(tmdbId, title, year, season, episode)) }
            catch (e: Exception) { ClipboardLogger.logAndCopy("SUBS-OS", "✗ ${e.message?.take(80)}") }
        }

        // 2. SubDL
        if (SUBDL_API_KEY.isNotBlank() && !SUBDL_API_KEY.startsWith("YOUR_")) {
            try { candidates.addAll(fetchSubDL(tmdbId, title, year, season, episode)) }
            catch (e: Exception) { ClipboardLogger.logAndCopy("SUBS-SDL", "✗ ${e.message?.take(80)}") }
        }

        // 3. Wyzie
        if (WYZIE_API_KEY.isNotBlank() && !WYZIE_API_KEY.startsWith("YOUR_")) {
            try { candidates.addAll(fetchWyzie(tmdbId, season, episode)) }
            catch (e: Exception) { ClipboardLogger.logAndCopy("SUBS-WYZIE", "✗ ${e.message?.take(80)}") }
        }

        if (candidates.isEmpty()) {
            ClipboardLogger.logAndCopy("SUBS", "❌ Không có candidate")
            return
        }

        candidates.sortWith(compareBy(
            { if (it.lang == "vi") 0 else 1 },
            { -it.downloads }
        ))
        ClipboardLogger.logAndCopy(
            "SUBS",
            "Top5: " + candidates.take(5).joinToString(" | ") { "${it.lang}(${it.source},dl=${it.downloads})" }
        )

        val selected = mutableListOf<Pair<String, String>>()
        var osAttempts = 0

        for (c in candidates) {
            if (selected.size >= MAX_TOTAL) break

            val hosted: String? = when (c.source) {
                "os" -> {
                    if (osAttempts >= MAX_DOWNLOAD_ATTEMPTS) {
                        ClipboardLogger.logAndCopy("SUBS-OS-DL", "⚠ Đã $osAttempts lần, skip")
                        null
                    } else {
                        osAttempts++
                        c.fileId?.let { downloadAndHostFromOpenSubtitles(it) }
                    }
                }
                "sdl", "wyzie" -> c.directUrl?.let { downloadAndHost(it, c.source) }
                else -> null
            }
            if (hosted == null) continue

            selected.add(c.lang to hosted)
            ClipboardLogger.logAndCopy("SUBS-PICK", "✓ ${c.lang} từ ${c.source} (${selected.size}/$MAX_TOTAL)")
        }

        ClipboardLogger.logAndCopy("SUBS", "→ Emit ${selected.size} phụ đề (đã giải nén + host local)")
        selected.forEach { (lang, localUrl) ->
            try {
                subtitleCallback.invoke(
                    newSubtitleFile(
                        SubtitleHelper.fromTwoLettersToLanguage(lang) ?: lang,
                        localUrl
                    )
                )
                ClipboardLogger.logAndCopy("SUBS-EMIT", "✓ $lang → $localUrl")
            } catch (e: Exception) {
                ClipboardLogger.logAndCopy("SUBS-EMIT", "✗ $lang: ${e.message?.take(60)}")
            }
        }
    }

    // =====================================================
    // Nguồn: OpenSubtitles
    // =====================================================
    private suspend fun fetchOpenSubtitles(
        tmdbId: String?, title: String?, year: Int?, season: Int?, episode: Int?
    ): List<Candidate> {
        val out = mutableListOf<Candidate>()
        val params = buildString {
            append("languages=vi,en")
            if (!tmdbId.isNullOrBlank()) append("&tmdb_id=$tmdbId")
            else if (!title.isNullOrBlank()) {
                append("&query=${URLEncoder.encode(title, "UTF-8")}")
                if (year != null) append("&year=$year")
            }
            if (season != null && episode != null) append("&season_number=$season&episode_number=$episode")
        }
        val resp = app.get(
            "https://api.opensubtitles.com/api/v1/subtitles?$params",
            headers = mapOf(
                "Api-Key" to OPENSUBTITLES_API_KEY,
                "User-Agent" to "Vrock v1.0",
                "Accept" to "application/json"
            ),
            timeout = 8L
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
            out.add(Candidate(lang, "os", fileId, null, attr.optInt("download_count", 0)))
            if (lang == "vi") vi++ else en++
        }
        ClipboardLogger.logAndCopy("SUBS-OS", "→ $vi vi, $en en")
        return out
    }

    // =====================================================
    // Nguồn: SubDL
    // =====================================================
    private suspend fun fetchSubDL(
        tmdbId: String?, title: String?, year: Int?, season: Int?, episode: Int?
    ): List<Candidate> {
        val out = mutableListOf<Candidate>()
        val params = buildString {
            append("api_key=$SUBDL_API_KEY")
            append("&languages=vi,en")
            if (!tmdbId.isNullOrBlank()) append("&tmdb_id=$tmdbId")
            else if (!title.isNullOrBlank()) {
                append("&film_name=${URLEncoder.encode(title, "UTF-8")}")
                if (year != null) append("&year=$year")
            }
            if (season != null && episode != null) append("&type=tv&season_number=$season&episode_number=$episode")
            else append("&type=movie")
        }
        val resp = app.get("https://api.subdl.com/api/v1/subtitles?$params", timeout = 8L).text
        if (!resp.trimStart().startsWith("{")) {
            ClipboardLogger.logAndCopy("SUBS-SDL", "✗ Trả HTML: ${resp.take(80)}")
            return out
        }
        val json = JSONObject(resp)
        if (!json.optBoolean("status", false)) return out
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
        return out
    }

    // =====================================================
    // Nguồn: Wyzie
    // =====================================================
    private suspend fun fetchWyzie(
        tmdbId: String?, season: Int?, episode: Int?
    ): List<Candidate> {
        val out = mutableListOf<Candidate>()
        if (tmdbId.isNullOrBlank()) return out
        val params = buildString {
            append("key=$WYZIE_API_KEY")
            append("&id=$tmdbId")
            append("&language=vi,en")
            if (season != null && episode != null) append("&season=$season&episode=$episode")
        }
        val resp = app.get("https://sub.wyzie.io/search?$params", timeout = 8L).text
        if (!resp.trimStart().startsWith("[")) {
            ClipboardLogger.logAndCopy("SUBS-WYZIE", "✗ Không phải JSON array: ${resp.take(80)}")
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
            out.add(Candidate(lang, "wyzie", null, directUrl, obj.optInt("downloadCount", 0)))
            if (lang == "vi") vi++ else en++
        }
        ClipboardLogger.logAndCopy("SUBS-WYZIE", "→ $vi vi, $en en")
        return out
    }

    // =====================================================
    // OpenSubtitles: 2 bước (download API → link → tải .gz → giải nén)
    // =====================================================
    private suspend fun downloadAndHostFromOpenSubtitles(fileId: Int): String? {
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
                requestBody = body.toRequestBody("application/json".toMediaType()),
                timeout = 8L
            ).text

            if (!resp.trimStart().startsWith("{")) {
                ClipboardLogger.logAndCopy("SUBS-OS-DL", "✗ Không phải JSON: ${resp.take(80)}")
                return null
            }
            val link = JSONObject(resp).optString("link", "")
            if (link.isBlank()) return null
            downloadAndHost(link, "os")
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("SUBS-OS-DL", "✗ ${e.message?.take(80)}")
            null
        }
    }

    // =====================================================
    // Tải file phụ đề → giải nén (.gz/.zip) → phát hiện encoding → host local
    // =====================================================
    private suspend fun downloadAndHost(url: String, source: String): String? {
        return try {
            ClipboardLogger.logAndCopy("SUB-DL", "↓ [$source] ${url.take(100)}")
            val resp = app.get(url, timeout = 10L)
            if (resp.code !in 200..299) {
                ClipboardLogger.logAndCopy("SUB-DL", "✗ code=${resp.code}")
                return null
            }
            val raw = resp.body?.bytes() ?: return null
            if (raw.size < 16) return null

            val decoded: String? = when {
                // GZIP magic: 0x1F 0x8B
                raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte() -> {
                    try {
                        val un = GZIPInputStream(ByteArrayInputStream(raw)).use { readBounded(it, MAX_SUB_BYTES) }
                        decodeText(un)
                    } catch (_: Throwable) { null }
                }
                // ZIP magic: 0x50 0x4B
                raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte() -> {
                    extractFromZip(raw)
                }
                else -> decodeText(raw)
            }

            if (decoded.isNullOrBlank() || !looksLikeSubtitle(decoded)) {
                ClipboardLogger.logAndCopy("SUB-DL", "✗ Không phải phụ đề hợp lệ")
                return null
            }

            val ext = detectExt(decoded)
            val name = "sub_${subSeq.incrementAndGet()}.$ext"
            val localUrl = LocalSubServer.publish(name, decoded.toByteArray(Charsets.UTF_8))
            if (localUrl == null) {
                ClipboardLogger.logAndCopy("SUB-DL", "✗ Không host được")
                return null
            }
            ClipboardLogger.logAndCopy("SUB-DL", "✓ $ext → $localUrl (${decoded.length} chars)")
            localUrl
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("SUB-DL", "✗ ${e.message?.take(80)}")
            null
        }
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val buf = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < limit) {
            val n = stream.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun extractFromZip(raw: ByteArray): String? {
        var best: String? = null
        var bestScore = -1
        try {
            ZipInputStream(ByteArrayInputStream(raw)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.lowercase()
                    if (name.contains("__macosx") || name.contains("sample")) continue
                    if (!name.endsWith(".srt") && !name.endsWith(".vtt")
                        && !name.endsWith(".ass") && !name.endsWith(".ssa")) continue
                    val bytes = readBounded(zis, MAX_SUB_BYTES)
                    val text = decodeText(bytes) ?: continue
                    if (!looksLikeSubtitle(text)) continue
                    var score = 10
                    if (name.endsWith(".srt")) score += 20
                    if (name.endsWith(".vtt")) score += 15
                    score += minOf(bytes.size / 1024, 50)
                    if (score > bestScore) {
                        bestScore = score
                        best = text
                    }
                }
            }
        } catch (_: Throwable) {}
        return best
    }

    private fun decodeText(bytes: ByteArray): String? {
        if (bytes.size < 8) return null
        // BOM
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        return try {
            String(bytes, Charsets.UTF_8)
        } catch (_: Throwable) {
            try { String(bytes, java.nio.charset.Charset.forName("windows-1258")) }
            catch (_: Throwable) { String(bytes, Charsets.UTF_8) }
        }
    }

    private fun looksLikeSubtitle(text: String): Boolean {
        val sample = text.trimStart().take(2048)
        if (sample.length < 16) return false
        val low = sample.lowercase()
        if (low.startsWith("<!doctype") || low.startsWith("<html")) return false
        return sample.contains("-->") || low.startsWith("webvtt")
            || low.contains("[script info]") || low.contains("dialogue:")
    }

    private fun detectExt(text: String): String {
        val head = text.trimStart()
        return when {
            head.startsWith("WEBVTT", true) -> "vtt"
            head.contains("[Script Info]", true) -> "ass"
            else -> "srt"
        }
    }
}
