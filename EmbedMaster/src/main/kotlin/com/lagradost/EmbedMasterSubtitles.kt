package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

internal object EmbedMasterLog {
    private val buffer = StringBuilder()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun getContext(): Context? {
        EmbedMasterExtractor.appContext?.let { return it }
        runCatching { EmbedMasterSubtitleStore.getAppContext() }.getOrNull()?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    fun logAndCopy(tag: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$ts][$tag] $message"
        Log.d("EmbedMaster-Log", line)
        synchronized(buffer) {
            if (buffer.length > 24_000) {
                buffer.delete(0, buffer.length - 12_000)
            }
            buffer.append(line).append('\n')
            val fullText = buffer.toString()
            val ctx = getContext() ?: return
            runCatching {
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("embedmaster_logs", fullText))
                    }
                }
            }
        }
    }

    fun reset() {
        synchronized(buffer) {
            buffer.setLength(0)
        }
    }
}

object EmbedMasterSubtitles {
    private const val DEFAULT_SUBDL_API_KEY = ""

    private data class SubtitleCandidate(
        val source: String,
        val langLabel: String,
        val url: String,
        val releaseHint: String
    )

    private fun resolveSubdlApiKey(ctx: Context?): String {
        val saved = ctx?.let {
            runCatching {
                it.getSharedPreferences(EmbedMasterSubtitleStore.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(EmbedMasterSubtitleStore.KEY_SUBDL_API, "")?.trim() ?: ""
            }.getOrDefault("")
        } ?: ""
        return saved.ifBlank { DEFAULT_SUBDL_API_KEY.trim() }
    }

    private fun appendSubExtFragment(url: String, formatHint: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".ass") || lower.contains(".ssa")) {
            return url
        }
        val cleanExt = when (formatHint.lowercase()) {
            "vtt", "webvtt" -> "vtt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            else -> "srt"
        }
        return "$url#file.$cleanExt"
    }

    private object SubdlLoopbackProxy {
        data class Entry(
            val zipUrl: String,
            val isTv: Boolean,
            val season: Int?,
            val episode: Int?,
            val ua: String
        )

        private var serverSocket: ServerSocket? = null
        private var port: Int = -1
        private val seq = AtomicInteger(0)
        private val entries = ConcurrentHashMap<String, Entry>()
        private val memCache = ConcurrentHashMap<String, Pair<String, ByteArray>>()

        @Synchronized
        fun ensureStarted(): Int {
            if (port > 0 && serverSocket?.isClosed == false) return port
            return runCatching {
                val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                port = ss.localPort
                Thread {
                    while (!ss.isClosed) {
                        try {
                            val client = ss.accept()
                            Thread { handleClient(client) }.apply { isDaemon = true }.start()
                        } catch (_: Exception) {
                            if (ss.isClosed) break
                        }
                    }
                }.apply { isDaemon = true }.start()
                port
            }.getOrDefault(-1)
        }

        fun register(
            zipUrl: String,
            isTv: Boolean,
            season: Int?,
            episode: Int?,
            ua: String
        ): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            if (entries.size > 200) entries.clear()
            val token = seq.incrementAndGet().toString()
            entries[token] = Entry(
                zipUrl = zipUrl,
                isTv = isTv,
                season = season,
                episode = episode,
                ua = ua
            )
            return "http://127.0.0.1:$p/subdl/$token.srt"
        }

        private fun handleClient(socket: Socket) {
            try {
                socket.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val rawPath = parts.getOrNull(1) ?: ""
                val token = Regex("""/subdl/(\d+)\.srt""").find(rawPath)?.groupValues?.getOrNull(1)
                val entry = token?.let { entries[it] }

                val out = socket.getOutputStream()
                if (token == null || entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val resolved = memCache[token] ?: fetchAndUnzip(entry)?.also { res ->
                    if (memCache.size >= 12) memCache.clear()
                    memCache[token] = res
                }

                if (resolved == null) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val (mime, bytes) = resolved
                val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $mime\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") {
                    out.write(bytes)
                }
                out.flush()
            } catch (_: Exception) {
            } finally {
                try { socket.close() } catch (_: Exception) { }
            }
        }

        private fun fetchAndUnzip(entry: Entry): Pair<String, ByteArray>? {
            val zipBytes = downloadBlocking(
                entry.zipUrl,
                mapOf("User-Agent" to entry.ua, "Referer" to "https://subdl.com/", "Accept" to "*/*")
            ) ?: return null
            if (zipBytes.isEmpty()) return null

            if (zipBytes.size >= 4 && zipBytes[0] == 0x50.toByte() && zipBytes[1] == 0x4B.toByte()) {
                val validExts = listOf(".srt", ".vtt", ".ass", ".ssa")
                val collected = mutableListOf<Pair<String, ByteArray>>()
                ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                    var ze = zis.nextEntry
                    while (ze != null) {
                        val name = ze.name ?: ""
                        val lower = name.lowercase()
                        if (!ze.isDirectory && !lower.contains("__macosx/") && validExts.any { lower.endsWith(it) }) {
                            val data = zis.readBytes()
                            if (data.isNotEmpty()) collected.add(name to data)
                        }
                        zis.closeEntry()
                        ze = zis.nextEntry
                    }
                }
                if (collected.isEmpty()) return null

                val best = collected.sortedWith(
                    compareBy<Pair<String, ByteArray>>(
                        { if (entry.isTv && !matchesEpisodeHint(it.first, entry.season, entry.episode)) 1 else 0 },
                        {
                            val l = it.first.lowercase()
                            when {
                                l.endsWith(".srt") -> 0
                                l.endsWith(".vtt") -> 1
                                else -> 2
                            }
                        }
                    )
                ).first()

                val mime = if (best.first.lowercase().endsWith(".vtt")) {
                    "text/vtt; charset=utf-8"
                } else {
                    "application/x-subrip; charset=utf-8"
                }
                return mime to best.second
            }

            val head = zipBytes.take(150).toByteArray().toString(Charsets.UTF_8).trimStart()
            if (head.startsWith("<!doctype", ignoreCase = true) || head.startsWith("<html", ignoreCase = true)) {
                return null
            }
            val mime = if (head.contains("WEBVTT", ignoreCase = true)) {
                "text/vtt; charset=utf-8"
            } else {
                "application/x-subrip; charset=utf-8"
            }
            return mime to zipBytes
        }

        private fun matchesEpisodeHint(fileName: String, season: Int?, episode: Int?): Boolean {
            if (season == null || episode == null) return true
            val lower = fileName.lowercase()
            val s2 = season.toString().padStart(2, '0')
            val e2 = episode.toString().padStart(2, '0')
            return listOf(
                "s${s2}e${e2}", "s${season}e${e2}", "s${s2}e${episode}",
                "${season}x${e2}", "${s2}x${e2}", "episode.${e2}", "episode_${e2}", "ep${e2}"
            ).any { lower.contains(it) }
        }

        private fun downloadBlocking(urlStr: String, headers: Map<String, String>): ByteArray? {
            var current = urlStr
            for (hop in 0..3) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(current).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 12_000
                        readTimeout = 12_000
                        requestMethod = "GET"
                        headers.forEach { (k, v) -> setRequestProperty(k, v) }
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")?.trim()
                        if (!loc.isNullOrBlank()) {
                            current = if (loc.startsWith("http", ignoreCase = true)) loc else URL(URL(current), loc).toString()
                            continue
                        }
                    }
                    if (code in 200..299) {
                        return conn.inputStream.use { it.readBytes() }
                    }
                    return null
                } catch (_: Exception) {
                    return null
                } finally {
                    conn?.disconnect()
                }
            }
            return null
        }
    }

    private suspend fun queryOpenSubtitlesRest(
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        imdbId: String
    ): List<SubtitleCandidate> {
        if (imdbId.isBlank()) return emptyList()
        val cleanId = imdbId.removePrefix("tt").trimStart('0').ifEmpty { imdbId.removePrefix("tt") }
        val headers = mapOf(
            "User-Agent" to "trailers.to-UA",
            "X-User-Agent" to "trailers.to-UA"
        )

        return listOf("vie" to "Vietnamese", "eng" to "English").amap { (langCode, langFallback) ->
            val out = mutableListOf<SubtitleCandidate>()
            runCatching {
                val url = if (isTv && season != null && episode != null) {
                    "https://rest.opensubtitles.org/search/episode-$episode/imdbid-$cleanId/season-$season/sublanguageid-$langCode"
                } else {
                    "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$langCode"
                }
                val res = app.get(url, headers = headers, timeout = 8L).text.trim()
                if (!res.startsWith("[")) return@runCatching
                val arr = JSONArray(res)

                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedBy { obj ->
                        when (obj.optString("SubFormat", "").lowercase()) {
                            "srt", "vtt" -> 0
                            else -> 1
                        }
                    }

                for (item in items.take(6)) {
                    val rawLink = item.optString("SubDownloadLink", "").trim()
                    if (!rawLink.startsWith("http")) continue
                    val directLink = rawLink
                        .replace("/filead/", "/subencoding-utf8/filead/")
                        .replace("/file/", "/subencoding-utf8/file/")
                        .removeSuffix(".gz")
                    val subFmt = item.optString("SubFormat", "srt")
                    val finalLink = appendSubExtFragment(directLink, subFmt)
                    val langName = item.optString("LanguageName", langFallback).trim()
                    val relName = item.optString("MovieReleaseName", "").trim()
                    out.add(
                        SubtitleCandidate(
                            source = "OpenSubtitles",
                            langLabel = langName,
                            url = finalLink,
                            releaseHint = relName
                        )
                    )
                }
            }
            out
        }.flatten()
    }

    private suspend fun queryOpenSubtitlesStremio(
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        imdbId: String,
        ua: String
    ): List<SubtitleCandidate> {
        if (imdbId.isBlank()) return emptyList()
        val url = if (isTv) {
            val s = season ?: 1
            val e = episode ?: 1
            "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$s:$e.json"
        } else {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
        }

        val out = mutableListOf<SubtitleCandidate>()
        runCatching {
            val text = app.get(url, headers = mapOf("User-Agent" to ua), timeout = 8L).text.trim()
            if (!text.startsWith("{")) return@runCatching
            val arr = JSONObject(text).optJSONArray("subtitles") ?: return@runCatching

            val viList = mutableListOf<SubtitleCandidate>()
            val enList = mutableListOf<SubtitleCandidate>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val subUrl = obj.optString("url", "").trim()
                if (!subUrl.startsWith("http")) continue
                val l = obj.optString("lang", "").lowercase()
                val rel = obj.optString("releaseGroup", "").ifBlank {
                    obj.optString("movieReleaseName", "")
                }.trim()
                val finalUrl = appendSubExtFragment(subUrl, "srt")
                when {
                    l == "vie" || l == "vi" -> if (viList.size < 5) {
                        viList.add(SubtitleCandidate("OpenSubtitles-V3", "Vietnamese", finalUrl, rel))
                    }
                    l == "eng" || l == "en" -> if (enList.size < 5) {
                        enList.add(SubtitleCandidate("OpenSubtitles-V3", "English", finalUrl, rel))
                    }
                }
            }
            out.addAll(viList)
            out.addAll(enList)
        }
        return out
    }

    private suspend fun querySubdl(
        isTv: Boolean,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        imdbId: String,
        apiKey: String,
        ua: String
    ): List<SubtitleCandidate> {
        if (apiKey.isBlank()) return emptyList()
        val encKey = URLEncoder.encode(apiKey, "UTF-8")
        val idParam = if (imdbId.startsWith("tt", ignoreCase = true)) {
            "imdb_id=${URLEncoder.encode(imdbId, "UTF-8")}"
        } else {
            "tmdb_id=$tmdbId"
        }
        val queryUrl = if (isTv) {
            val s = season ?: 1
            val e = episode ?: 1
            "https://api.subdl.com/api/v1/subtitles?api_key=$encKey&$idParam&type=tv&season_number=$s&episode_number=$e&languages=VI,EN"
        } else {
            "https://api.subdl.com/api/v1/subtitles?api_key=$encKey&$idParam&type=movie&languages=VI,EN"
        }

        val out = mutableListOf<SubtitleCandidate>()
        runCatching {
            val resp = app.get(
                queryUrl,
                headers = mapOf("User-Agent" to ua, "Accept" to "application/json"),
                timeout = 10L
            )
            if (resp.code !in 200..299) {
                EmbedMasterLog.logAndCopy("SubDL", "HTTP ${resp.code}: ${resp.text.take(150)}")
                return@runCatching
            }
            val json = JSONObject(resp.text)
            if (!json.optBoolean("status", false)) {
                EmbedMasterLog.logAndCopy("SubDL", "API status=false: ${json.optString("error")}")
                return@runCatching
            }
            val subs = json.optJSONArray("subtitles") ?: return@runCatching

            val viItems = mutableListOf<JSONObject>()
            val enItems = mutableListOf<JSONObject>()
            for (i in 0 until subs.length()) {
                val obj = subs.optJSONObject(i) ?: continue
                val l = obj.optString("language", "").lowercase()
                if (l.contains("vietnam") || l == "vi" || l == "vie") {
                    viItems.add(obj)
                } else if (l.contains("english") || l == "en" || l == "eng") {
                    enItems.add(obj)
                }
            }

            val sortedVi = viItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(5)
            val sortedEn = enItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(5)

            for ((langName, list) in listOf("Vietnamese" to sortedVi, "English" to sortedEn)) {
                for (item in list) {
                    val rawPath = item.optString("url", "").trim()
                    if (rawPath.isBlank()) continue
                    val fullZipUrl = when {
                        rawPath.startsWith("http", ignoreCase = true) -> rawPath
                        rawPath.startsWith("/") -> "https://dl.subdl.com$rawPath"
                        else -> "https://dl.subdl.com/$rawPath"
                    }
                    val proxyUrl = SubdlLoopbackProxy.register(
                        fullZipUrl,
                        isTv,
                        season,
                        episode,
                        ua
                    ) ?: continue
                    val release = item.optString("release_name", "").ifBlank {
                        item.optString("name", "")
                    }.trim()
                    out.add(
                        SubtitleCandidate(
                            source = "SubDL",
                            langLabel = langName,
                            url = proxyUrl,
                            releaseHint = release
                        )
                    )
                }
            }
        }.onFailure { ex ->
            EmbedMasterLog.logAndCopy("SubDL Err", "${ex.message}")
        }
        return out
    }

    internal suspend fun load(
        ctx: Context?,
        isTv: Boolean,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        imdbId: String,
        ua: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        val subdlKey = resolveSubdlApiKey(ctx)

        val candidates = listOf(0, 1, 2).amap { idx ->
            when (idx) {
                0 -> queryOpenSubtitlesRest(isTv, season, episode, imdbId)
                1 -> queryOpenSubtitlesStremio(isTv, season, episode, imdbId, ua)
                else -> querySubdl(isTv, tmdbId, season, episode, imdbId, subdlKey, ua)
            }
        }.flatten()

        val seenUrls = HashSet<String>()
        var count = 0
        for (cand in candidates) {
            if (!seenUrls.add(cand.url)) continue
            val label = "${cand.langLabel} • ${cand.source}" +
                (if (cand.releaseHint.isNotBlank()) " (${cand.releaseHint.take(28)})" else "")
            subtitleCallback.invoke(SubtitleFile(label, cand.url))
            count++
        }

        val srcInfo = if (subdlKey.isNotBlank()) "OpenSubtitles + SubDL" else "OpenSubtitles"
        EmbedMasterLog.logAndCopy("Subtitles", "Đã nạp danh sách $count phụ đề ($srcInfo)")
        return count
    }
}
