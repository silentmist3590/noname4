package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object NxshaSubtitles {
    private const val TAG = "Subs"
    private const val REST_OS_UA = "trailers.to-UA"
    private const val MAX_SUB_BYTES = 10 * 1024 * 1024

    private data class MediaMeta(val imdbId: String, val title: String)
    private class Candidate(val lang: String, val key: String, val resolve: suspend () -> String?)

    private val metaCache = ConcurrentHashMap<String, MediaMeta>()

    suspend fun fetch(tmdbId: String, isTv: Boolean, season: Int?, episode: Int?): List<SubtitleFile> {
        val candidates: List<Candidate> = coroutineScope {
            listOf(
                async { guard("OpenSubRest") { searchRestOpenSubs(tmdbId, isTv, season, episode) } },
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

    private suspend fun resolveMediaMeta(tmdbId: String, isTv: Boolean): MediaMeta {
        val cacheKey = "${if (isTv) "tv" else "movie"}:$tmdbId"
        metaCache[cacheKey]?.let { return it }

        val kind = if (isTv) "tv" else "movie"
        val url = "${NxshaConfig.TMDB_API}/$kind/$tmdbId?api_key=${NxshaConfig.TMDB_KEY}&append_to_response=external_ids"
        return try {
            val txt = app.get(url, timeout = 8L).text.trim()
            if (!txt.startsWith("{")) return MediaMeta("", "")
            val obj = JSONObject(txt)
            val imdb = obj.optString("imdb_id")
                .ifBlank { obj.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
                .takeIf { it.startsWith("tt", ignoreCase = true) }
                .orEmpty()
            val title = obj.optString("title")
                .ifBlank { obj.optString("name") }
                .ifBlank { obj.optString("original_title") }
                .ifBlank { obj.optString("original_name") }
                .trim()
            MediaMeta(imdb, title).also { metaCache[cacheKey] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            MediaMeta("", "")
        }
    }

    // ===== OpenSubtitles công khai không cần API Key (rest.opensubtitles.org + Stremio fallback) =====
    private suspend fun searchRestOpenSubs(id: String, isTv: Boolean, s: Int?, e: Int?): List<Candidate> {
        val meta = resolveMediaMeta(id, isTv)
        val imdbDigits = meta.imdbId.removePrefix("tt").trim()
            .takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?.let { it.trimStart('0').ifEmpty { it } }
        val restHeaders = mapOf(
            "User-Agent" to REST_OS_UA,
            "X-User-Agent" to REST_OS_UA
        )

        suspend fun queryRestLang(osLang: String, normLang: String): List<Candidate> {
            val urls = mutableListOf<String>()
            if (!imdbDigits.isNullOrBlank()) {
                if (isTv && s != null && e != null) {
                    urls.add("https://rest.opensubtitles.org/search/episode-$e/imdbid-$imdbDigits/season-$s/sublanguageid-$osLang")
                } else {
                    urls.add("https://rest.opensubtitles.org/search/imdbid-$imdbDigits/sublanguageid-$osLang")
                }
            } else if (meta.title.isNotBlank()) {
                val q = URLEncoder.encode(meta.title, "UTF-8").replace("+", "%20")
                if (isTv && s != null && e != null) {
                    urls.add("https://rest.opensubtitles.org/search/episode-$e/query-$q/season-$s/sublanguageid-$osLang")
                }
                urls.add("https://rest.opensubtitles.org/search/query-$q/sublanguageid-$osLang")
            }

            val out = mutableListOf<Candidate>()
            for (u in urls) {
                if (out.size >= NxshaConfig.MAX_SUBS_PER_LANG) break
                try {
                    val res = app.get(u, headers = restHeaders, timeout = 10L).text.trim()
                    if (!res.startsWith("[")) continue
                    val arr = JSONArray(res)
                    val sorted = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                        .sortedWith(
                            compareBy<JSONObject>(
                                {
                                    when (it.optString("SubFormat", "").lowercase()) {
                                        "vtt", "srt" -> 0
                                        else -> 1
                                    }
                                },
                                { if (it.optString("SubHearingImpaired", "0") == "1") 1 else 0 }
                            ).thenByDescending { it.optString("SubDownloadsCnt", "0").toIntOrNull() ?: 0 }
                        )
                    for (item in sorted) {
                        if (out.size >= NxshaConfig.MAX_SUBS_PER_LANG) break
                        val fmt = item.optString("SubFormat", "").lowercase()
                        if (fmt.isNotBlank() && fmt !in listOf("srt", "vtt")) continue
                        val idFile = item.optString("IDSubtitleFile", "").trim()
                        val gzLink = item.optString("SubDownloadLink", "").trim()
                        val utf8Url = if (idFile.isNotBlank()) {
                            "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$idFile"
                        } else ""
                        if (utf8Url.isBlank() && !gzLink.startsWith("http")) continue
                        val key = if (idFile.isNotBlank()) "osrest:$idFile" else "osrest:$gzLink"
                        out.add(Candidate(normLang, key) { resolveRestOpenSub(utf8Url, gzLink, fmt.ifBlank { "srt" }) })
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                }
            }
            return out
        }

        val viList = queryRestLang("vie", "vi").toMutableList()
        var stremioCache: JSONArray? = null
        suspend fun fetchStremioArr(): JSONArray? {
            stremioCache?.let { return it }
            if (meta.imdbId.isBlank()) return null
            val key = if (isTv) "series/${meta.imdbId}:${s ?: 1}:${e ?: 1}" else "movie/${meta.imdbId}"
            return try {
                val txt = app.get("https://opensubtitles-v3.strem.io/subtitles/$key.json", timeout = 8L).text.trim()
                if (txt.startsWith("{")) JSONObject(txt).optJSONArray("subtitles")?.also { stremioCache = it } else null
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                null
            }
        }

        if (viList.size < NxshaConfig.MAX_SUBS_PER_LANG && meta.imdbId.isNotBlank()) {
            val arr = fetchStremioArr()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (viList.size >= NxshaConfig.MAX_SUBS_PER_LANG) break
                    val o = arr.optJSONObject(i) ?: continue
                    val l = o.optString("lang", "").lowercase()
                    if (l != "vie" && l != "vi") continue
                    val u = o.optString("url", "").trim()
                    if (!u.startsWith("http") || viList.any { it.key == "osstrem:$u" }) continue
                    viList.add(Candidate("vi", "osstrem:$u") { u })
                }
            }
        }
        if (viList.isNotEmpty()) return viList

        val enList = queryRestLang("eng", "en").toMutableList()
        if (enList.size < NxshaConfig.MAX_SUBS_PER_LANG && meta.imdbId.isNotBlank()) {
            val arr = fetchStremioArr()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (enList.size >= NxshaConfig.MAX_SUBS_PER_LANG) break
                    val o = arr.optJSONObject(i) ?: continue
                    val l = o.optString("lang", "").lowercase()
                    if (l != "eng" && l != "en") continue
                    val u = o.optString("url", "").trim()
                    if (!u.startsWith("http") || enList.any { it.key == "osstrem:$u" }) continue
                    enList.add(Candidate("en", "osstrem:$u") { u })
                }
            }
        }
        return enList
    }

    private suspend fun resolveRestOpenSub(utf8Url: String, gzUrl: String, ext: String): String? = withContext(Dispatchers.IO) {
        if (utf8Url.isNotBlank()) {
            val ok = runCatching {
                val conn = (URL(utf8Url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", REST_OS_UA)
                }
                try {
                    conn.responseCode in 200..299
                } finally {
                    conn.disconnect()
                }
            }.getOrDefault(false)
            if (ok) return@withContext utf8Url
        }
        if (gzUrl.startsWith("http")) {
            return@withContext downloadGzipSub(gzUrl, ext)
        }
        utf8Url.takeIf { it.isNotBlank() }
    }

    private suspend fun downloadGzipSub(url: String, ext: String): String? = withContext(Dispatchers.IO) {
        val ctx = NxshaExtractor.appContext ?: return@withContext null
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", REST_OS_UA)
        }
        try {
            if (conn.responseCode !in 200..299) return@withContext null
            val bytes = conn.inputStream.use { rawStream ->
                GZIPInputStream(rawStream).use { gzis ->
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (total < MAX_SUB_BYTES) {
                        val n = gzis.read(buf, 0, minOf(buf.size, MAX_SUB_BYTES - total))
                        if (n <= 0) break
                        baos.write(buf, 0, n)
                        total += n
                    }
                    baos.toByteArray()
                }
            }
            if (bytes.size < 20) return@withContext null
            val safeExt = if (ext.equals("vtt", true)) "vtt" else "srt"
            val out = File(ctx.cacheDir, "nxsha_os_${System.currentTimeMillis()}_${url.hashCode()}.$safeExt")
            out.writeBytes(bytes)
            out.toURI().toString()
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    // ===== Wyzie =====
    private suspend fun searchWyzie(id: String, isTv: Boolean, s: Int?, e: Int?): List<Candidate> {
        var url = "${NxshaConfig.WYZIE_API}?id=$id"
        if (isTv && s != null && e != null) url += "&season=$s&episode=$e"
        val txt = app.get(url).text.trim()
        if (!txt.startsWith("[")) return emptyList()
        val arr = JSONArray(txt)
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

    // ===== OpenSubtitles (REST API v1 - tùy chọn khi có API key riêng) =====
    private suspend fun searchOpenSubs(id: String, isTv: Boolean, s: Int?, e: Int?): List<Candidate> {
        if (!keyReady(NxshaConfig.OPENSUBTITLES_API_KEY)) {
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
