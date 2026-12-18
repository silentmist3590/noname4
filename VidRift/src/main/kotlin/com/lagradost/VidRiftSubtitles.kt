package com.lagradost

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object VidRiftSubtitles {
    private const val TAG = "VidRiftSubs"
    private const val MAX_ARCHIVE_BYTES = 12 * 1024 * 1024
    private const val QUOTA_PER_SOURCE = 2

    private val tmdbHosts = listOf(
        "https://tmdb-proxy.silentmist3590.workers.dev/3",
        "https://api.themoviedb.org/3",
        "https://api.tmdb.org/3"
    )
    private const val TMDB_KEY = "c3d997893bf55c01f39f821b53781547"

    private data class ResolvedMediaMeta(
        val imdbId: String,
        val title: String,
        val year: Int?
    )

    private val metaCache = ConcurrentHashMap<String, ResolvedMediaMeta>()

    internal data class ExternalSubCandidate(
        val source: String,
        val langCode: String, // "vi" or "en"
        val langLabel: String,
        val url: String,
        val fallbackUrl: String = "",
        val releaseHint: String = "",
        val headers: Map<String, String> = emptyMap()
    )

    private object ExternalSubProxy {
        private data class Entry(
            val primaryUrl: String,
            val fallbackUrl: String,
            val headers: Map<String, String>,
            val isTv: Boolean,
            val season: Int?,
            val episode: Int?
        )

        private var serverSocket: ServerSocket? = null
        private var listenPort: Int = -1
        private val seq = AtomicInteger(0)
        private val pool = Executors.newCachedThreadPool()
        private val entries = Collections.synchronizedMap(
            object : LinkedHashMap<String, Entry>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
                    size > 1000
            }
        )
        private val memCache = Collections.synchronizedMap(
            object : LinkedHashMap<String, ByteArray>(32, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
                    size > 24
            }
        )

        @Volatile
        private var cachedClient: OkHttpClient? = null

        private fun client(): OkHttpClient {
            cachedClient?.let { return it }
            return synchronized(this) {
                cachedClient ?: app.baseClient.newBuilder()
                    .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(25, TimeUnit.SECONDS)
                    .build()
                    .also { cachedClient = it }
            }
        }

        @Synchronized
        private fun ensureStarted(): Int {
            val current = serverSocket
            if (current != null && !current.isClosed && listenPort > 0) return listenPort
            return runCatching {
                val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                listenPort = ss.localPort
                Thread {
                    while (!ss.isClosed) {
                        val client = try {
                            ss.accept()
                        } catch (_: Exception) {
                            break
                        }
                        pool.execute { handleClient(client) }
                    }
                }.apply { isDaemon = true }.start()
                listenPort
            }.getOrDefault(-1)
        }

        fun register(
            primaryUrl: String,
            fallbackUrl: String,
            headers: Map<String, String>,
            isTv: Boolean,
            season: Int?,
            episode: Int?
        ): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            val token = seq.incrementAndGet().toString()
            entries[token] = Entry(
                primaryUrl = primaryUrl,
                fallbackUrl = fallbackUrl,
                headers = headers,
                isTv = isTv,
                season = season,
                episode = episode
            )
            return "http://127.0.0.1:$p/extsub/$token.vtt"
        }

        private fun handleClient(socket: Socket) {
            try {
                socket.soTimeout = 25_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val reqLine = reader.readLine() ?: return
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val parts = reqLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val path = parts.getOrNull(1).orEmpty()
                val token = Regex("""/extsub/(\d+)\.vtt""").find(path)?.groupValues?.getOrNull(1)
                val entry = token?.let { entries[it] }
                val out = socket.getOutputStream()

                if (token == null || entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val vttBytes = memCache[token] ?: fetchAndNormalize(entry)?.also { res ->
                    memCache[token] = res
                }

                if (vttBytes == null || vttBytes.isEmpty()) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val hdr = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/vtt; charset=utf-8\r\n" +
                    "Content-Length: ${vttBytes.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") {
                    out.write(vttBytes)
                }
                out.flush()
            } catch (_: Exception) {
            } finally {
                runCatching { socket.close() }
            }
        }

        private fun fetchAndNormalize(entry: Entry): ByteArray? {
            val urls = listOf(entry.primaryUrl, entry.fallbackUrl).filter { it.isNotBlank() }.distinct()
            for (u in urls) {
                val raw = downloadBytes(u, entry.headers) ?: continue
                if (raw.size < 12) continue
                val text = extractSubtitleText(raw, entry.isTv, entry.season, entry.episode) ?: continue
                val vtt = convertAnySubToWebVtt(text)
                if (vtt.length > 10) {
                    return vtt.toByteArray(Charsets.UTF_8)
                }
            }
            return null
        }

        private fun downloadBytes(url: String, headers: Map<String, String>): ByteArray? {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "*/*")
                .apply {
                    if (!headers.containsKey("User-Agent")) {
                        header(
                            "User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
                        )
                    }
                    headers.forEach { (k, v) -> header(k, v) }
                }
                .build()

            return runCatching {
                client().newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val stream = resp.body?.byteStream() ?: return@use null
                    readBoundedBytes(stream, MAX_ARCHIVE_BYTES)
                }
            }.getOrNull()
        }

        private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray {
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                baos.write(buf, 0, n)
                total += n
            }
            return baos.toByteArray()
        }

        private fun extractSubtitleText(raw: ByteArray, isTv: Boolean, season: Int?, episode: Int?): String? {
            // 1. ZIP (SubDL)
            if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte()) {
                var bestScore = Int.MIN_VALUE
                var bestText: String? = null
                runCatching {
                    ZipInputStream(ByteArrayInputStream(raw)).use { zis ->
                        while (true) {
                            val ze = zis.nextEntry ?: break
                            if (ze.isDirectory) {
                                zis.closeEntry()
                                continue
                            }
                            val name = ze.name.orEmpty().lowercase()
                            if (name.contains("__macosx") || name.contains("sample")) {
                                zis.closeEntry()
                                continue
                            }
                            if (!name.endsWith(".srt") && !name.endsWith(".vtt") &&
                                !name.endsWith(".ass") && !name.endsWith(".ssa")
                            ) {
                                zis.closeEntry()
                                continue
                            }
                            val bytes = readBoundedBytes(zis, MAX_ARCHIVE_BYTES)
                            zis.closeEntry()
                            val text = decodeTextBytes(bytes)
                            if (!looksLikeSubtitle(text)) continue
                            var score = when {
                                name.endsWith(".vtt") -> 45
                                name.endsWith(".srt") -> 40
                                else -> 20
                            }
                            if (isTv && episode != null) {
                                val sNum = season ?: 1
                                if (matchesEpisodeHint(name, sNum, episode)) {
                                    score += 200
                                }
                            }
                            score += minOf(bytes.size / 1024, 100)
                            if (score > bestScore) {
                                bestScore = score
                                bestText = text
                            }
                        }
                    }
                }
                return bestText
            }

            // 2. GZIP (OpenSubtitles .gz)
            if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
                return runCatching {
                    GZIPInputStream(ByteArrayInputStream(raw)).use { gzis ->
                        val bytes = readBoundedBytes(gzis, MAX_ARCHIVE_BYTES)
                        decodeTextBytes(bytes).takeIf { looksLikeSubtitle(it) }
                    }
                }.getOrNull()
            }

            // 3. Bỏ qua RAR / 7z
            if ((raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte()) ||
                (raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte())
            ) {
                return null
            }

            val text = decodeTextBytes(raw)
            return text.takeIf { looksLikeSubtitle(it) }
        }

        private fun matchesEpisodeHint(fileName: String, season: Int, episode: Int): Boolean {
            val s2 = season.toString().padStart(2, '0')
            val e2 = episode.toString().padStart(2, '0')
            return listOf(
                "s${s2}e${e2}", "s${season}e${e2}", "s${s2}e${episode}",
                "${season}x${e2}", "${s2}x${e2}", "episode.$e2", "episode_$e2", "ep$e2", "e$e2"
            ).any { fileName.contains(it) }
        }

        private fun decodeTextBytes(bytes: ByteArray): String {
            if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
            val start = if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) 3 else 0
            return String(bytes, start, bytes.size - start, Charsets.UTF_8)
        }

        private fun looksLikeSubtitle(text: String): Boolean {
            val head = text.trimStart('\uFEFF').trimStart().take(300).lowercase()
            if (head.isBlank() || head.startsWith("<!doctype") || head.startsWith("<html") || head.startsWith("{")) {
                return false
            }
            return text.contains("-->") || head.contains("webvtt") || text.contains("Dialogue:", ignoreCase = true)
        }

        private fun convertAnySubToWebVtt(raw: String): String {
            val clean = raw.trimStart('\uFEFF').replace("\r\n", "\n").replace('\r', '\n').trimStart()
            if (clean.startsWith("WEBVTT", ignoreCase = true)) {
                return clean
            }
            if (clean.contains("Dialogue:", ignoreCase = true) && !clean.contains("-->")) {
                val out = StringBuilder("WEBVTT\n\n")
                for (line in clean.lines()) {
                    if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
                    val parts = line.substringAfter(':').split(",", limit = 10)
                    if (parts.size < 10) continue
                    val startTs = normalizeAssTime(parts[1].trim())
                    val endTs = normalizeAssTime(parts[2].trim())
                    val text = parts[9]
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace(Regex("""\{[^}]*\}"""), "")
                        .trim()
                    if (text.isNotEmpty()) {
                        out.append(startTs).append(" --> ").append(endTs).append('\n')
                            .append(text).append("\n\n")
                    }
                }
                return out.toString()
            }
            // SRT -> WebVTT
            val srtTime = Regex("""(\d{1,2}:\d{2}:\d{2}),(\d{3})""")
            val converted = srtTime.replace(clean, "$1.$2")
            return "WEBVTT\n\n$converted"
        }

        private fun normalizeAssTime(t: String): String {
            val parts = t.split(":")
            if (parts.size != 3) return t
            val h = parts[0].padStart(2, '0')
            val m = parts[1].padStart(2, '0')
            val secParts = parts[2].split(".")
            val s = secParts.getOrNull(0)?.padStart(2, '0') ?: "00"
            val ms = (secParts.getOrNull(1) ?: "0").padEnd(3, '0').take(3)
            return "$h:$m:$s.$ms"
        }
    }

    private suspend fun resolveMeta(isTv: Boolean, tmdbId: String): ResolvedMediaMeta {
        val cacheKey = "${if (isTv) "tv" else "movie"}:$tmdbId"
        metaCache[cacheKey]?.let { return it }

        val kind = if (isTv) "tv" else "movie"
        for (host in tmdbHosts) {
            val url = "$host/$kind/$tmdbId?api_key=$TMDB_KEY&append_to_response=external_ids"
            try {
                val text = app.get(url, timeout = 10L).text.trim()
                if (!text.startsWith("{")) continue
                val obj = JSONObject(text)
                if (obj.has("status_code")) continue
                val imdb = obj.optString("imdb_id", "")
                    .ifBlank { obj.optJSONObject("external_ids")?.optString("imdb_id", "").orEmpty() }
                    .takeIf { it.startsWith("tt", ignoreCase = true) }
                    .orEmpty()
                val title = obj.optString("title", "")
                    .ifBlank { obj.optString("name", "") }
                    .ifBlank { obj.optString("original_title", "") }
                    .ifBlank { obj.optString("original_name", "") }
                    .trim()
                val year = obj.optString(if (isTv) "first_air_date" else "release_date", "")
                    .take(4).toIntOrNull()
                val meta = ResolvedMediaMeta(imdb, title, year)
                metaCache[cacheKey] = meta
                return meta
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return ResolvedMediaMeta("", "", null)
    }

    private fun pickViOrEnFallback(
        viList: List<ExternalSubCandidate>,
        enList: List<ExternalSubCandidate>
    ): List<ExternalSubCandidate> {
        return if (viList.isNotEmpty()) {
            viList.take(QUOTA_PER_SOURCE)
        } else {
            enList.take(QUOTA_PER_SOURCE)
        }
    }

    private suspend fun queryOpenSubtitles(
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        meta: ResolvedMediaMeta
    ): List<ExternalSubCandidate> {
        val restHeaders = mapOf(
            "User-Agent" to "trailers.to-UA",
            "X-User-Agent" to "trailers.to-UA"
        )
        val imdbDigits = meta.imdbId.removePrefix("tt").trim()
            .takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?.let { it.trimStart('0').ifEmpty { it } }

        suspend fun queryRestLang(osLang: String, normLang: String, labelBase: String): List<ExternalSubCandidate> {
            val urls = mutableListOf<String>()
            if (!imdbDigits.isNullOrBlank()) {
                if (isTv && season != null && episode != null) {
                    urls.add("https://rest.opensubtitles.org/search/episode-$episode/imdbid-$imdbDigits/season-$season/sublanguageid-$osLang")
                } else {
                    urls.add("https://rest.opensubtitles.org/search/imdbid-$imdbDigits/sublanguageid-$osLang")
                }
            } else if (meta.title.isNotBlank()) {
                val q = URLEncoder.encode(meta.title, "UTF-8").replace("+", "%20")
                if (isTv && season != null && episode != null) {
                    urls.add("https://rest.opensubtitles.org/search/episode-$episode/query-$q/season-$season/sublanguageid-$osLang")
                }
                urls.add("https://rest.opensubtitles.org/search/query-$q/sublanguageid-$osLang")
            }

            val out = mutableListOf<ExternalSubCandidate>()
            for (u in urls) {
                if (out.size >= QUOTA_PER_SOURCE) break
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
                        if (out.size >= QUOTA_PER_SOURCE) break
                        val fmt = item.optString("SubFormat", "").lowercase()
                        if (fmt.isNotBlank() && fmt !in listOf("srt", "vtt", "ass", "ssa")) continue
                        val idFile = item.optString("IDSubtitleFile", "").trim()
                        val gzLink = item.optString("SubDownloadLink", "").trim()
                        val stremioUtf8 = if (idFile.isNotBlank()) {
                            "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$idFile"
                        } else ""
                        val primary = stremioUtf8.ifBlank { gzLink }
                        if (!primary.startsWith("http")) continue
                        val fallback = if (stremioUtf8.isNotBlank() && gzLink.startsWith("http")) gzLink else ""
                        val rel = item.optString("MovieReleaseName", "").trim()
                        out.add(
                            ExternalSubCandidate(
                                source = "OpenSub",
                                langCode = normLang,
                                langLabel = labelBase,
                                url = primary,
                                fallbackUrl = fallback,
                                releaseHint = rel
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            return out
        }

        // Trước tiên tìm 2 phụ đề Việt; chỉ tìm Anh nếu không có Việt
        val viList = queryRestLang("vie", "vi", "Tiếng Việt").toMutableList()

        // Bổ sung từ opensubtitles-v3.strem.io nếu REST chưa đủ
        var stremioCacheArr: JSONArray? = null
        suspend fun fetchStremioArr(): JSONArray? {
            stremioCacheArr?.let { return it }
            if (meta.imdbId.isBlank()) return null
            val key = if (isTv) "series/${meta.imdbId}:${season ?: 1}:${episode ?: 1}" else "movie/${meta.imdbId}"
            return try {
                val txt = app.get("https://opensubtitles-v3.strem.io/subtitles/$key.json", timeout = 10L).text.trim()
                if (txt.startsWith("{")) JSONObject(txt).optJSONArray("subtitles")?.also { stremioCacheArr = it } else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

        if (viList.size < QUOTA_PER_SOURCE && meta.imdbId.isNotBlank()) {
            val arr = fetchStremioArr()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (viList.size >= QUOTA_PER_SOURCE) break
                    val o = arr.optJSONObject(i) ?: continue
                    val l = o.optString("lang", "").lowercase()
                    if (l != "vie" && l != "vi") continue
                    val u = o.optString("url", "").trim()
                    if (!u.startsWith("http") || viList.any { it.url == u }) continue
                    val rel = o.optString("releaseGroup", "").ifBlank { o.optString("movieReleaseName", "") }.trim()
                    viList.add(ExternalSubCandidate("OpenSub", "vi", "Tiếng Việt", u, releaseHint = rel))
                }
            }
        }

        if (viList.isNotEmpty()) return viList.take(QUOTA_PER_SOURCE)

        val enList = queryRestLang("eng", "en", "English").toMutableList()
        if (enList.size < QUOTA_PER_SOURCE && meta.imdbId.isNotBlank()) {
            val arr = fetchStremioArr()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (enList.size >= QUOTA_PER_SOURCE) break
                    val o = arr.optJSONObject(i) ?: continue
                    val l = o.optString("lang", "").lowercase()
                    if (l != "eng" && l != "en") continue
                    val u = o.optString("url", "").trim()
                    if (!u.startsWith("http") || enList.any { it.url == u }) continue
                    val rel = o.optString("releaseGroup", "").ifBlank { o.optString("movieReleaseName", "") }.trim()
                    enList.add(ExternalSubCandidate("OpenSub", "en", "English", u, releaseHint = rel))
                }
            }
        }
        return enList.take(QUOTA_PER_SOURCE)
    }

    private suspend fun querySubdl(
        ctx: Context?,
        isTv: Boolean,
        tmdbId: String,
        season: Int?,
        episode: Int?,
        meta: ResolvedMediaMeta
    ): List<ExternalSubCandidate> {
        val apiKey = VidRiftSubtitleStore.getSubdlApiKey(ctx)
        val viList = mutableListOf<ExternalSubCandidate>()
        val enList = mutableListOf<ExternalSubCandidate>()
        val sdHeaders = mapOf("Referer" to "https://subdl.com/", "Accept" to "application/json")

        if (apiKey.isNotBlank()) {
            val params = mutableListOf(
                "api_key=${URLEncoder.encode(apiKey, "UTF-8")}",
                "languages=VI,EN",
                "subs_per_page=20"
            )
            when {
                meta.imdbId.isNotBlank() -> params.add("imdb_id=${URLEncoder.encode(meta.imdbId, "UTF-8")}")
                tmdbId.isNotBlank() -> params.add("tmdb_id=$tmdbId")
                meta.title.isNotBlank() -> params.add("film_name=${URLEncoder.encode(meta.title, "UTF-8")}")
            }
            if (isTv) {
                params.add("type=tv")
                if (season != null) params.add("season_number=$season")
                if (episode != null) params.add("episode_number=$episode")
            } else {
                params.add("type=movie")
            }

            try {
                val resp = app.get(
                    "https://api.subdl.com/api/v1/subtitles?${params.joinToString("&")}",
                    headers = mapOf("Accept" to "application/json"),
                    timeout = 10L
                )
                if (resp.code in 200..299 && resp.text.trimStart().startsWith("{")) {
                    val json = JSONObject(resp.text)
                    val arr = json.optJSONArray("subtitles")
                    if (arr != null) {
                        val rawVi = mutableListOf<JSONObject>()
                        val rawEn = mutableListOf<JSONObject>()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val l = o.optString("language", "").ifBlank { o.optString("lang", "") }.lowercase()
                            when {
                                l.contains("vietnam") || l == "vi" || l == "vie" -> rawVi.add(o)
                                l.contains("english") || l == "en" || l == "eng" -> rawEn.add(o)
                            }
                        }
                        fun toCand(obj: JSONObject, code: String, label: String): ExternalSubCandidate? {
                            val p = obj.optString("url", "").ifBlank { obj.optString("download_url", "") }.trim()
                            if (p.isBlank()) return null
                            val full = when {
                                p.startsWith("http", ignoreCase = true) -> p
                                p.startsWith("/") -> "https://dl.subdl.com$p"
                                else -> "https://dl.subdl.com/$p"
                            }
                            val rel = obj.optString("release_name", "").ifBlank { obj.optString("name", "") }.trim()
                            return ExternalSubCandidate("SubDL", code, label, full, releaseHint = rel, headers = sdHeaders)
                        }
                        rawVi.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }
                            .mapNotNull { toCand(it, "vi", "Tiếng Việt") }
                            .take(QUOTA_PER_SOURCE)
                            .forEach { viList.add(it) }
                        if (viList.isEmpty()) {
                            rawEn.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }
                                .mapNotNull { toCand(it, "en", "English") }
                                .take(QUOTA_PER_SOURCE)
                                .forEach { enList.add(it) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (ex: Exception) {
                Log.d(TAG, "SubDL API err: ${ex.message}")
            }
        }

        return pickViOrEnFallback(viList, enList)
    }

    private suspend fun queryWyzie(
        ctx: Context?,
        isTv: Boolean,
        tmdbId: String,
        season: Int?,
        episode: Int?,
        meta: ResolvedMediaMeta
    ): List<ExternalSubCandidate> {
        val apiKey = VidRiftSubtitleStore.getWyzieApiKey(ctx)
        if (apiKey.isBlank()) return emptyList()

        val targetId = meta.imdbId.ifBlank { tmdbId }
        if (targetId.isBlank()) return emptyList()

        val params = mutableListOf(
            "id=${URLEncoder.encode(targetId, "UTF-8")}",
            "language=vi,en",
            "key=${URLEncoder.encode(apiKey, "UTF-8")}"
        )
        if (isTv && season != null && episode != null) {
            params.add("season=$season")
            params.add("episode=$episode")
        }

        val url = "https://sub.wyzie.io/search?${params.joinToString("&")}"
        val viList = mutableListOf<ExternalSubCandidate>()
        val enList = mutableListOf<ExternalSubCandidate>()

        try {
            val resp = app.get(url, headers = mapOf("Accept" to "application/json"), timeout = 10L)
            if (resp.code !in 200..299) {
                Log.d(TAG, "Wyzie HTTP ${resp.code}")
                return emptyList()
            }
            val txt = resp.text.trim()
            if (!txt.startsWith("[")) return emptyList()
            val arr = JSONArray(txt)
            val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .sortedWith(
                    compareBy<JSONObject>(
                        { if (it.optBoolean("isHearingImpaired", false)) 1 else 0 },
                        {
                            when (it.optString("format", "").lowercase()) {
                                "vtt", "srt" -> 0
                                else -> 1
                            }
                        }
                    )
                )

            for (item in items) {
                val subUrl = item.optString("url", "").trim()
                if (!subUrl.startsWith("http", ignoreCase = true)) continue
                val lang = item.optString("language", "").lowercase()
                val disp = item.optString("display", "").lowercase()
                val rel = item.optString("release", "")
                    .ifBlank { item.optString("fileName", "") }
                    .ifBlank { item.optString("source", "") }
                    .trim()
                when {
                    lang == "vi" || lang.startsWith("vi-") || disp.contains("vietnam") -> {
                        if (viList.size < QUOTA_PER_SOURCE) {
                            viList.add(ExternalSubCandidate("Wyzie", "vi", "Tiếng Việt", subUrl, releaseHint = rel))
                        }
                    }
                    lang == "en" || lang.startsWith("en-") || disp.contains("english") -> {
                        if (enList.size < QUOTA_PER_SOURCE) {
                            enList.add(ExternalSubCandidate("Wyzie", "en", "English", subUrl, releaseHint = rel))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (ex: Exception) {
            Log.d(TAG, "Wyzie err: ${ex.message}")
        }

        return pickViOrEnFallback(viList, enList)
    }

    /**
     * Nạp song song phụ đề từ OpenSubtitles, SubDL và Wyzie Subs.
     * Quy tắc: tối đa 02 phụ đề Việt mỗi nguồn; nếu không có phụ đề Việt thì lấy tối đa 02 phụ đề Anh.
     */
    internal suspend fun collectExternalSubtitles(
        ctx: Context?,
        isTv: Boolean,
        tmdbId: String,
        season: Int?,
        episode: Int?
    ): List<SubtitleFile> {
        val meta = resolveMeta(isTv, tmdbId)

        val perSourceResults = coroutineScope {
            listOf(
                async(Dispatchers.IO) { queryOpenSubtitles(isTv, season, episode, meta) },
                async(Dispatchers.IO) { querySubdl(ctx, isTv, tmdbId, season, episode, meta) },
                async(Dispatchers.IO) { queryWyzie(ctx, isTv, tmdbId, season, episode, meta) }
            ).awaitAll()
        }

        val allRaw = perSourceResults.flatten()
        val hasAnyVi = allRaw.any { it.langCode == "vi" }
        // Nếu đã có phụ đề Việt từ ít nhất 1 nguồn ngoài, chỉ giữ Việt để danh sách gọn;
        // nếu không có phụ đề Việt nào, giữ tối đa 2 phụ đề Anh từ mỗi nguồn có kết quả.
        val filtered = if (hasAnyVi) {
            allRaw.filter { it.langCode == "vi" }
        } else {
            allRaw.filter { it.langCode == "en" }
        }

        val out = mutableListOf<SubtitleFile>()
        val seenUrls = HashSet<String>()
        for (cand in filtered) {
            if (!seenUrls.add(cand.url)) continue
            val proxied = ExternalSubProxy.register(
                primaryUrl = cand.url,
                fallbackUrl = cand.fallbackUrl,
                headers = cand.headers,
                isTv = isTv,
                season = season,
                episode = episode
            ) ?: continue
            val hint = if (cand.releaseHint.isNotBlank()) " (${cand.releaseHint.take(26)})" else ""
            val label = "${cand.langLabel} • ${cand.source}$hint"
            out.add(SubtitleFile(label, proxied))
        }

        return out
    }
}
