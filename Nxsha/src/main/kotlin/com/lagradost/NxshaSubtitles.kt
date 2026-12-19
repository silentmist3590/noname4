package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

object NxshaSubtitles {
    private const val TAG = "Subs"

    private class Candidate(val lang: String, val key: String, val resolve: suspend () -> String?)

    suspend fun fetch(tmdbId: String, isTv: Boolean, season: Int?, episode: Int?): List<SubtitleFile> {
        val candidates: List<Candidate> = coroutineScope {
            listOf(
                async { guard("Wyzie") { searchWyzie(tmdbId, isTv, season, episode) } },
                async { guard("OpenSubtitles") { searchOpenSubs(tmdbId, isTv, season, episode) } },
                async { guard("SubDL") { searchSubdl(tmdbId, isTv, season, episode) } }
            ).awaitAll().flatten()
        }

        val picked = pick(candidates)
        NxshaLogger.i(TAG, "Tìm được ${candidates.size} phụ đề, chọn ${picked.size}")

        return coroutineScope {
            picked.map { c -> async { resolveOne(c) } }.awaitAll().filterNotNull()
        }
    }

    private suspend fun guard(name: String, block: suspend () -> List<Candidate>): List<Candidate> = try {
        withTimeoutOrNull(NxshaConfig.PROVIDER_TIMEOUT_MS) { block() } ?: run {
            NxshaLogger.w(TAG, "$name quá thời gian")
            emptyList()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NxshaLogger.w(TAG, "$name lỗi: ${e.message}")
        emptyList()
    }

    private fun pick(all: List<Candidate>): List<Candidate> {
        val uniq = all.distinctBy { it.key }
        val vi = uniq.filter { it.lang == "vi" }.take(NxshaConfig.MAX_SUBS_PER_LANG)
        if (vi.isNotEmpty()) return vi
        return uniq.filter { it.lang == "en" }.take(NxshaConfig.MAX_SUBS_PER_LANG)
    }

    private suspend fun resolveOne(c: Candidate): SubtitleFile? = try {
        withTimeoutOrNull(NxshaConfig.PROVIDER_TIMEOUT_MS) { c.resolve() }
            ?.let { newSubtitleFile(labelOf(c.lang), it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NxshaLogger.w(TAG, "Resolve ${c.key} lỗi: ${e.message}")
        null
    }

    private fun labelOf(lang: String): String = if (lang == "vi") "Vietnamese" else "English"

    private fun normalizeLang(raw: String): String? = when (raw.trim().lowercase()) {
        "vi", "vie", "vietnamese", "tiếng việt" -> "vi"
        "en", "eng", "english" -> "en"
        else -> null
    }

    private fun keyReady(key: String): Boolean = key.isNotBlank() && !key.startsWith("YOUR_")

    // ===== Wyzie =====
    private suspend fun searchWyzie(id: String, isTv: Boolean, s: Int?, e: Int?): List<Candidate> {
        var url = "${NxshaConfig.WYZIE_API}?id=$id"
        if (isTv && s != null && e != null) url += "&season=$s&episode=$e"
        val arr = JSONArray(app.get(url).text)
        val out = mutableListOf<Candidate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val raw = o.optString("url").takeIf { it.isNotBlank() } ?: continue
            val lang = normalizeLang(o.optString("language")) ?: continue
            val u = if (raw.startsWith("http")) raw else "https://sub.wyzie.ru$raw"
            out.add(Candidate(lang, "wyzie:$u") { u })
        }
        return out
    }

    // ===== OpenSubtitles (REST API v1) =====
    private suspend fun searchOpenSubs(id: String, isTv: Boolean, s: Int?, e: Int?): List<Candidate> {
        if (!keyReady(NxshaConfig.OPENSUBTITLES_API_KEY)) {
            NxshaLogger.w(TAG, "Chưa điền OPENSUBTITLES_API_KEY, bỏ qua OpenSubtitles")
            return emptyList()
        }
        val type = if (isTv) "episode" else "movie"
        var url = "${NxshaConfig.OPENSUBS_API}/subtitles?tmdb_id=$id&type=$type&languages=vi,en&order_by=download_count"
        if (isTv && s != null && e != null) url += "&season_number=$s&episode_number=$e"
        val headers = mapOf(
            "Api-Key" to NxshaConfig.OPENSUBTITLES_API_KEY,
            "User-Agent" to NxshaConfig.OPENSUBTITLES_USER_AGENT,
            "Accept" to "application/json"
        )
        val json = JSONObject(app.get(url, headers = headers).text)
        val data = json.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<Candidate>()
        for (i in 0 until data.length()) {
            val attrs = data.optJSONObject(i)?.optJSONObject("attributes") ?: continue
            val lang = normalizeLang(attrs.optString("language")) ?: continue
            val fileId = attrs.optJSONArray("files")?.optJSONObject(0)?.optInt("file_id", 0) ?: 0
            if (fileId == 0) continue
            out.add(Candidate(lang, "os:$fileId") { resolveOpenSubs(fileId) })
        }
        return out
    }

    private suspend fun resolveOpenSubs(fileId: Int): String? = withContext(Dispatchers.IO) {
        val conn = (URL("${NxshaConfig.OPENSUBS_API}/download").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Api-Key", NxshaConfig.OPENSUBTITLES_API_KEY)
            setRequestProperty("User-Agent", NxshaConfig.OPENSUBTITLES_USER_AGENT)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        try {
            conn.outputStream.use { it.write("""{"file_id":$fileId}""".toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                NxshaLogger.w(TAG, "OpenSubtitles download HTTP $code")
                return@withContext null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(text).optString("link").takeIf { it.isNotBlank() }
        } finally {
            conn.disconnect()
        }
    }

    // ===== SubDL =====
    private suspend fun searchSubdl(id: String, isTv: Boolean, s: Int?, e: Int?): List<Candidate> {
        if (!keyReady(NxshaConfig.SUBDL_API_KEY)) {
            NxshaLogger.w(TAG, "Chưa điền SUBDL_API_KEY, bỏ qua SubDL")
            return emptyList()
        }
        val type = if (isTv) "tv" else "movie"
        var url = "${NxshaConfig.SUBDL_API}?api_key=${NxshaConfig.SUBDL_API_KEY}&tmdb_id=$id&type=$type&languages=VI,EN"
        if (isTv && s != null && e != null) url += "&season_number=$s&episode_number=$e"
        val json = JSONObject(app.get(url).text)
        val arr = json.optJSONArray("subtitles") ?: return emptyList()
        val out = mutableListOf<Candidate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val lang = normalizeLang(o.optString("lang").ifBlank { o.optString("language") }) ?: continue
            val path = o.optString("url").takeIf { it.isNotBlank() } ?: continue
            val full = if (path.startsWith("http")) path else "${NxshaConfig.SUBDL_DL}$path"
            out.add(Candidate(lang, "subdl:$full") { downloadSubdl(full) })
        }
        return out
    }

    private suspend fun downloadSubdl(url: String): String? = withContext(Dispatchers.IO) {
        val ctx = NxshaExtractor.appContext ?: return@withContext null
        val bytes = URL(url).openStream().use { it.readBytes() }
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val n = entry.name.lowercase()
                if (!entry.isDirectory && (n.endsWith(".srt") || n.endsWith(".vtt"))) {
                    val ext = if (n.endsWith(".vtt")) "vtt" else "srt"
                    val out = File(ctx.cacheDir, "nxsha_subdl_${System.currentTimeMillis()}.$ext")
                    out.writeBytes(zip.readBytes())
                    return@withContext out.toURI().toString()
                }
                entry = zip.nextEntry
            }
        }
        null
    }
}
