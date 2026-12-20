package com.lagradost

import android.util.Base64
import com.lagradost.cloudstream3.*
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
    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private const val MAX_SUB_BYTES = 10 * 1024 * 1024
    private const val WEB_SUB_TIMEOUT_MS = 12_000L

    private data class MediaMeta(val imdbId: String, val title: String)
    private class Candidate(val lang: String, val key: String, val resolve: suspend () -> String?)

    private val metaCache = ConcurrentHashMap<String, MediaMeta>()

    private val TR_REGEX = Regex("""<tr\b[^>]*>(.*?)</tr>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SUB_LANG_REGEX = Regex("""class="sub-lang"[^>]*>([^<]+)<""", RegexOption.IGNORE_CASE)
    private val RATING_REGEX = Regex("""class="rating-cell"[^>]*>.*?>(-?\d+)<""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SUB_HREF_REGEX = Regex("""href="(/subtitles/[^"]+)"""", RegexOption.IGNORE_CASE)
    private val DATA_LINK_REGEX = Regex("""data-link="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val YIFY_ZIP_REGEX = Regex("""href="([^"]*subtitle/[^"]+\.zip)"""", RegexOption.IGNORE_CASE)

    suspend fun fetch(tmdbId: String, isTv: Boolean, season: Int?, episode: Int?): List<SubtitleFile> {
        val meta = resolveMediaMeta(tmdbId, isTv)
        val candidates: List<Candidate> = coroutineScope {
            listOf(
                async { guard("NxshaApi") { searchNxshaApiSubs(tmdbId, isTv, season, episode) } },
                async { guard("OpenSubRest") { searchRestOpenSubs(meta, isTv, season, episode) } },
                async { guard("YtsWeb", WEB_SUB_TIMEOUT_MS) { searchYtsWebSubs(meta, isTv) } },
                async { guard("Wyzie") { searchWyzie(tmdbId, isTv, season, episode) } },
                async { guard("OpenSubtitles") { searchOpenSubs(tmdbId, isTv, season, episode) } },
                async { guard("SubDL") { searchSubdl(tmdbId, isTv, season, episode) } }
            ).awaitAll().flatten()
        }

        val uniq = candidates.distinctBy { it.key }
        val viCandidates = uniq.filter { it.lang == "vi" }.take(NxshaConfig.MAX_SUBS_PER_LANG * 2)
        val enCandidates = uniq.filter { it.lang == "en" }.take(NxshaConfig.MAX_SUBS_PER_LANG * 2)

        val resolvedVi = resolveBatch(viCandidates, NxshaConfig.MAX_SUBS_PER_LANG)
        val finalSubs = if (resolvedVi.isNotEmpty()) {
            resolvedVi
        } else {
            resolveBatch(enCandidates, NxshaConfig.MAX_SUBS_PER_LANG)
        }
        NxshaLogger.i(TAG, "Tìm được ${uniq.size} ứng viên (VI=${viCandidates.size}, EN=${enCandidates.size}), chọn ${finalSubs.size}")
        return finalSubs
    }

    private suspend fun resolveBatch(list: List<Candidate>, limit: Int): List<SubtitleFile> {
        if (list.isEmpty()) return emptyList()
        val resolved = coroutineScope {
            list.map { c -> async { resolveOne(c) } }.awaitAll().filterNotNull()
        }
        return resolved.take(limit)
    }

    private suspend fun guard(
        name: String,
        timeoutMs: Long = NxshaConfig.PROVIDER_TIMEOUT_MS,
        block: suspend () -> List<Candidate>
    ): List<Candidate> = try {
        withTimeoutOrNull(timeoutMs) { block() } ?: run {
            NxshaLogger.w(TAG, "$name quá thời gian")
            emptyList()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NxshaLogger.w(TAG, "$name lỗi: ${e.message}")
        emptyList()
    } catch (e: LinkageError) {
        NxshaLogger.w(TAG, "$name không tương thích API: ${e.message}")
        emptyList()
    }

    private suspend fun resolveOne(c: Candidate): SubtitleFile? = try {
        withTimeoutOrNull(NxshaConfig.PROVIDER_TIMEOUT_MS) { c.resolve() }
            ?.let { SubtitleFile(labelOf(c.lang), it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NxshaLogger.w(TAG, "Resolve ${c.key} lỗi: ${e.message}")
        null
    } catch (e: LinkageError) {
        NxshaLogger.w(TAG, "Resolve ${c.key} không tương thích API: ${e.message}")
        null
    }

    private fun labelOf(lang: String): String = if (lang == "vi") "Vietnamese" else "English"

    private fun normalizeLang(raw: String): String? {
        val cleaned = raw.trim().lowercase()
        val base = cleaned.substringBefore('-').substringBefore('_').trim()
        return when {
            cleaned == "tiếng việt" || base == "vi" || base == "vie" || base == "vietnamese" -> "vi"
            base == "en" || base == "eng" || base == "english" -> "en"
            else -> null
        }
    }

    // ===== Phụ đề trực tiếp từ /api/subtitles của nxsha.space (không cần API key riêng) =====
    private suspend fun searchNxshaApiSubs(
        tmdbId: String,
        isTv: Boolean,
        season: Int?,
        episode: Int?
    ): List<Candidate> {
        val items = NxshaApi.fetchSubtitlesJson(tmdbId, isTv, season, episode)
        if (items.isEmpty()) return emptyList()
        val out = mutableListOf<Candidate>()
        for ((lang, title, uri) in items) {
            if (!uri.startsWith("http", ignoreCase = true)) continue
            val normLang = normalizeLang(lang) ?: normalizeLang(title) ?: continue
            out.add(Candidate(normLang, "nxsha:$uri") { uri })
        }
        return out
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

    // ===== Nguồn web HTML không cần API Key: yts-subs.com + yifysubtitles.ch (cho phim lẻ) =====
    private suspend fun searchYtsWebSubs(meta: MediaMeta, isTv: Boolean): List<Candidate> {
        if (isTv || meta.imdbId.isBlank()) return emptyList()
        val out = mutableListOf<Candidate>()
        out.addAll(scrapeYtsMirror(NxshaConfig.YTS_SUBS_BASE, meta.imdbId, useBase64DataLink = true))
        if (out.none { it.lang == "vi" }) {
            out.addAll(scrapeYtsMirror(NxshaConfig.YIFY_SUBS_BASE, meta.imdbId, useBase64DataLink = false))
        }
        return out
    }

    private suspend fun scrapeYtsMirror(baseUrl: String, imdbId: String, useBase64DataLink: Boolean): List<Candidate> {
        val headers = mapOf(
            "User-Agent" to WEB_UA,
            "Accept-Language" to "vi,en;q=0.9",
            "Referer" to "$baseUrl/"
        )
        val html = try {
            app.get("$baseUrl/movie-imdb/$imdbId", headers = headers, timeout = 8L).text
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        if (html.isBlank()) return emptyList()

        data class Row(val lang: String, val rating: Int, val detailUrl: String)
        val rows = mutableListOf<Row>()
        for (m in TR_REGEX.findAll(html)) {
            val rowHtml = m.groupValues[1]
            val rawLang = SUB_LANG_REGEX.find(rowHtml)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val normLang = normalizeLang(rawLang) ?: continue
            val href = SUB_HREF_REGEX.find(rowHtml)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val rating = RATING_REGEX.find(rowHtml)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val fullDetail = if (href.startsWith("http")) href else "$baseUrl$href"
            rows.add(Row(normLang, rating, fullDetail))
        }

        val viTop = rows.filter { it.lang == "vi" }.sortedByDescending { it.rating }.take(NxshaConfig.MAX_SUBS_PER_LANG)
        val enTop = rows.filter { it.lang == "en" }.sortedByDescending { it.rating }.take(NxshaConfig.MAX_SUBS_PER_LANG)
        val selected = viTop.ifEmpty { enTop }

        val prefix = if (useBase64DataLink) "yts" else "yify"
        return selected.map { row ->
            Candidate(row.lang, "$prefix:${row.detailUrl}") {
                resolveYtsDetail(row.detailUrl, baseUrl, useBase64DataLink, prefix)
            }
        }
    }

    private suspend fun resolveYtsDetail(
        detailUrl: String,
        baseUrl: String,
        useBase64DataLink: Boolean,
        prefix: String
    ): String? {
        val headers = mapOf(
            "User-Agent" to WEB_UA,
            "Accept-Language" to "vi,en;q=0.9",
            "Referer" to "$baseUrl/"
        )
        val detailHtml = try {
            app.get(detailUrl, headers = headers, timeout = 8L).text
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }

        val zipUrl = if (useBase64DataLink) {
            val b64 = DATA_LINK_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)?.trim() ?: return null
            runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8).trim() }
                .getOrNull()
                ?.takeIf { it.startsWith("http") }
                ?: return null
        } else {
            val href = YIFY_ZIP_REGEX.find(detailHtml)?.groupValues?.getOrNull(1)?.trim() ?: return null
            if (href.startsWith("http")) href else "$baseUrl$href"
        }

        return downloadZipSub(zipUrl, referer = detailUrl, prefix = prefix)
    }

    // ===== OpenSubtitles công khai không cần API Key (rest.opensubtitles.org + Stremio fallback) =====
    private suspend fun searchRestOpenSubs(meta: MediaMeta, isTv: Boolean, s: Int?, e: Int?): List<Candidate> {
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
                    val res = app.get(u, headers = restHeaders, timeout = 8L).text.trim()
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
                    readCappedBytes(gzis)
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

    private suspend fun downloadZipSub(url: String, referer: String? = null, prefix: String = "zip"): String? =
        withContext(Dispatchers.IO) {
            val ctx = NxshaExtractor.appContext ?: return@withContext null
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", WEB_UA)
                if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
            }
            try {
                if (conn.responseCode !in 200..299) return@withContext null
                val zipBytes = conn.inputStream.use { readCappedBytes(it) }
                if (zipBytes.size < 32) return@withContext null
                ZipInputStream(zipBytes.inputStream()).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val n = entry.name.lowercase()
                        if (!entry.isDirectory && (n.endsWith(".srt") || n.endsWith(".vtt"))) {
                            val ext = if (n.endsWith(".vtt")) "vtt" else "srt"
                            val data = readCappedBytes(zip)
                            if (data.size >= 20) {
                                val out = File(
                                    ctx.cacheDir,
                                    "nxsha_${prefix}_${System.currentTimeMillis()}_${url.hashCode()}.$ext"
                                )
                                out.writeBytes(data)
                                return@withContext out.toURI().toString()
                            }
                        }
                        entry = zip.nextEntry
                    }
                }
                null
            } catch (_: Exception) {
                null
            } finally {
                conn.disconnect()
            }
        }

    private fun readCappedBytes(stream: java.io.InputStream): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < MAX_SUB_BYTES) {
            val n = stream.read(buf, 0, minOf(buf.size, MAX_SUB_BYTES - total))
            if (n <= 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray()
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
            out.add(Candidate(lang, "subdl:$full") { downloadZipSub(full, prefix = "subdl") })
        }
        return out
    }
}
