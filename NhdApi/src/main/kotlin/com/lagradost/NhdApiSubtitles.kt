package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume

/**
 * Bộ tải phụ đề nâng cấp kết hợp tài liệu https://nhdapi.com/#api + cơ chế của VidupProvider:
 * 1) Mọi lời gọi OkHttp đều dùng suspendCancellableCoroutine để hủy socket NGAY khi hết timeout (không bao giờ treo SSE video).
 * 2) Gắn fragment đuôi file (#file.srt / #file.vtt) qua appendSubExtFragment(), sửa lỗi nhdapi gắn sai "type":"vtt" cho subs5.strem.io (SRT).
 * 3) Proxy loopback giải nén file .zip SubDL theo yêu cầu (SubdlLoopbackProxy), giữ RAM siêu nhẹ cho Android TV 7.
 * 4) OpenSub REST gửi đủ User-Agent + X-User-Agent: trailers.to-UA, trimStart('0') IMDb, rewrite /subencoding-utf8/.
 * 5) SubDL đọc đúng field "language" (fallback "lang"), ưu tiên bản không Hearing Impaired.
 */
object NhdApiSubtitles {
    private val mapper = jacksonObjectMapper()
    private const val REST_OS_UA = "trailers.to-UA"
    private val subClient by lazy {
        CloudflareHelper.safeClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Thực thi HTTP call bất đồng bộ có hủy socket thật sự khi coroutine timeout/cancel.
     */
    private suspend fun executeCancellable(req: Request): Pair<Int, String> =
        suspendCancellableCoroutine { cont ->
            val call = subClient.newCall(req)
            cont.invokeOnCancellation {
                try { call.cancel() } catch (_: Throwable) { }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(-1 to (e.message ?: "IOException"))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val code = resp.code
                        val body = try { resp.body?.string().orEmpty() } catch (_: Throwable) { "" }
                        if (cont.isActive) cont.resume(code to body)
                    }
                }
            })
        }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SubCandidate(val lang: String, val label: String, val url: String, val source: String, val tier: String)

    /**
     * Tạo SubtitleFile bằng constructor trực tiếp (giống VidupProvider) để tránh
     * NoSuchMethodError giữa bản compile cloudstream3:pre-release và APK CloudStream 4.5.2!
     */
    @Suppress("DEPRECATION")
    fun makeSubtitleFile(lang: String, url: String): SubtitleFile = SubtitleFile(lang, url)

    fun encodeSpaces(url: String): String = url.trim().replace(" ", "%20")

    fun appendSubExtFragment(url: String, formatHint: String = "srt", sourceHint: String = ""): String {
        val clean = encodeSpaces(url)
        val baseNoFrag = clean.substringBefore("#")
        val pathOnly = baseNoFrag.substringBefore("?").lowercase()
        val lowerNoFrag = baseNoFrag.lowercase()
        val lowerSrc = sourceHint.lowercase()

        // 1) Đuôi file rõ ràng trong URL path -> giữ nguyên
        if (pathOnly.endsWith(".vtt") || pathOnly.endsWith(".srt") || pathOnly.endsWith(".ass") ||
            pathOnly.endsWith(".ssa") || pathOnly.endsWith(".ttml") || pathOnly.endsWith(".xml")
        ) {
            return baseNoFrag
        }

        // 2) nhdapi.com gắn sai "type":"vtt" cho nguồn opensubtitles (subs5.strem.io) dù thực tế là SRT!
        // Nếu gắn #file.vtt, CloudStream toSubtitleMimeType() trả TEXT_VTT -> ExoPlayer không parse được SRT.
        if (lowerNoFrag.contains("subs5.strem.io") || lowerNoFrag.contains("strem.io/") ||
            lowerNoFrag.contains("opensubtitles.org/") || lowerNoFrag.contains("subencoding-") ||
            lowerSrc.contains("opensub")
        ) {
            return "$baseNoFrag#file.srt"
        }

        // 3) Chỉ dùng #file.vtt khi URL thật sự nằm ở đường dẫn /vtt/ hoặc formatHint là vtt/webvtt
        val ext = when {
            lowerNoFrag.contains("/vtt/") -> "vtt"
            formatHint.lowercase().trim() == "vtt" || formatHint.lowercase().trim() == "webvtt" -> "vtt"
            formatHint.lowercase().trim() == "ass" -> "ass"
            formatHint.lowercase().trim() == "ssa" -> "ssa"
            else -> "srt"
        }
        return "$baseNoFrag#file.$ext"
    }

    private fun detectLang(rawLabel: String, rawLang: String = ""): String {
        val combined = "$rawLang $rawLabel".lowercase().trim()
        return when {
            combined.contains("viet") || combined.contains("vie") || Regex("\\bvi\\b").containsMatchIn(combined) -> "vi"
            combined.contains("eng") || Regex("\\ben\\b").containsMatchIn(combined) -> "en"
            else -> ""
        }
    }

    /**
     * Proxy HTTP nội bộ chỉ tải & giải nén .zip SubDL khi người dùng thực sự chọn xem phụ đề đó.
     * Dùng cổng động (0) tránh xung đột cổng với NhdApiLocalProxy, cache tối đa 8 file cho Android TV 7 (1GB RAM).
     */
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

        fun register(zipUrl: String, isTv: Boolean, season: Int?, episode: Int?, ua: String): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            if (entries.size > 120) entries.clear()
            val token = seq.incrementAndGet().toString()
            entries[token] = Entry(zipUrl, isTv, season, episode, ua)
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
                    if (memCache.size >= 8) memCache.clear()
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
                if (method != "HEAD") out.write(bytes)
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
                val collected = ArrayList<Pair<String, ByteArray>>()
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

                val mime = if (best.first.lowercase().endsWith(".vtt")) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
                return mime to best.second
            }

            val head = zipBytes.take(150).toByteArray().toString(Charsets.UTF_8).trimStart()
            if (head.startsWith("<!doctype", ignoreCase = true) || head.startsWith("<html", ignoreCase = true)) return null
            val mime = if (head.contains("WEBVTT", ignoreCase = true)) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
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
                    if (code in 200..299) return conn.inputStream.use { it.readBytes() }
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

    suspend fun fetchNhdPlayerSubtitles(
        tmdbId: String,
        isTv: Boolean,
        season: Int?,
        episode: Int?
    ): List<SubCandidate> = withContext(Dispatchers.IO) {
        val url = NhdApiConfig.subtitlesApiUrl(tmdbId, isTv, season, episode)
        val base = PluginPrefs.baseUrl.trimEnd('/')
        val playerRef = NhdApiConfig.playerRefererUrl(tmdbId, isTv, season, episode)
        runCatching {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", CloudflareHelper.defaultUserAgent)
                .header("Referer", playerRef)
                .header("Origin", CloudflareHelper.normalizeOrigin(base).ifBlank { base })
                .header("Sec-Fetch-Dest", "empty")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Accept", "application/json")
                .build()

            val (code, bodyText) = executeCancellable(req)
            if (code !in 200..299) {
                NhdApiLogger.stage("SUBTITLE", "NHD /stream/subtitles HTTP $code")
                return@withContext emptyList()
            }
            val root = mapper.readTree(bodyText)
            if (!root.isArray) return@withContext emptyList()
            val out = ArrayList<SubCandidate>()
            for (item in root) {
                val rawUrl = item.path("file").asText("").ifBlank { item.path("url").asText("") }
                if (!rawUrl.startsWith("http")) continue
                val fmt = item.path("type").asText("vtt")
                val label = item.path("label").asText("").ifBlank { item.path("lang").asText("NHD") }
                val sourceTag = item.path("source").asText("nhd")
                val lang = detectLang(label, item.path("lang").asText(""))
                if (lang.isNotBlank()) {
                    out.add(SubCandidate(lang, "$label [$sourceTag]", appendSubExtFragment(rawUrl, fmt, sourceTag), "NHD-$sourceTag", "server"))
                }
            }
            val viCount = out.count { it.lang == "vi" }
            val enCount = out.count { it.lang == "en" }
            NhdApiLogger.stage("SUBTITLE", "NHD player subs HTTP $code: total=${root.size()} vi=$viCount en=$enCount")
            out.sortedBy { s ->
                when {
                    s.url.contains("cache.vdrk.site") -> 0
                    s.source.contains("v1") || s.source.contains("v2") -> 1
                    else -> 2
                }
            }
        }.onFailure {
            NhdApiLogger.stage("SUBTITLE", "NHD /stream/subtitles lỗi", it)
        }.getOrDefault(emptyList())
    }

    suspend fun loadBestSubtitles(
        tmdbId: String?,
        imdbId: String?,
        season: Int?,
        episode: Int?,
        serverSubs: List<SubtitleFile>,
        nhdPlayerSubs: List<SubCandidate> = emptyList(),
        emitImmediate: ((SubtitleFile) -> Unit)? = null,
        subtitleCallback: (SubtitleFile) -> Unit
    ) = withContext(Dispatchers.IO) {
        val seen = HashSet<String>()
        val emit = emitImmediate ?: { sf: SubtitleFile -> subtitleCallback(sf) }
        val isTv = season != null && episode != null

        // Thu kết quả độc lập từng nguồn (nếu 1 nguồn timeout thì các nguồn còn lại VẪN ĐƯỢC EMIT!)
        val collectedNhd = java.util.Collections.synchronizedList(ArrayList<SubCandidate>())
        if (nhdPlayerSubs.isNotEmpty()) collectedNhd.addAll(nhdPlayerSubs)
        val collectedExt = java.util.Collections.synchronizedList(ArrayList<SubCandidate>())

        // Tối đa 5s tổng thể, hủy socket OkHttp ngay khi hết giờ -> KHÔNG BAO GIỜ chặn SSE video!
        try {
            withTimeoutOrNull(5_000L) {
                coroutineScope {
                    val jobs = mutableListOf(
                        async {
                            if (collectedNhd.isEmpty() && !tmdbId.isNullOrBlank()) {
                                val list = withTimeoutOrNull(4_500L) {
                                    fetchNhdPlayerSubtitles(tmdbId, isTv, season, episode)
                                }.orEmpty()
                                if (list.isNotEmpty()) collectedNhd.addAll(list)
                            }
                        },
                        async {
                            withTimeoutOrNull(4_500L) { fetchOpenSubStremio(imdbId, season, episode) }?.let { collectedExt.addAll(it) }
                        },
                        async {
                            withTimeoutOrNull(4_500L) { fetchOpenSubRestLegacy(imdbId, season, episode) }?.let { collectedExt.addAll(it) }
                        },
                        async {
                            if (PluginPrefs.wyzieApiKey.isNotBlank()) {
                                withTimeoutOrNull(4_500L) {
                                    fetchWyzie(tmdbId, imdbId, season, episode, PluginPrefs.wyzieApiKey, "apikey")
                                }?.let { collectedExt.addAll(it) }
                            } else {
                                withTimeoutOrNull(3_000L) { fetchWyzie(tmdbId, imdbId, season, episode, "", "public") }?.let { collectedExt.addAll(it) }
                            }
                        },
                        async {
                            if (PluginPrefs.subdlApiKey.isNotBlank()) {
                                withTimeoutOrNull(4_500L) {
                                    fetchSubDl(tmdbId, imdbId, isTv, season, episode, PluginPrefs.subdlApiKey)
                                }?.let { collectedExt.addAll(it) }
                            }
                        },
                        async {
                            if (PluginPrefs.openSubApiKey.isNotBlank()) {
                                withTimeoutOrNull(4_000L) {
                                    fetchOpenSubOfficial(tmdbId, imdbId, season, episode, PluginPrefs.openSubApiKey, PluginPrefs.openSubBearerToken)
                                }?.let { collectedExt.addAll(it) }
                            }
                        }
                    )
                    jobs.awaitAll()
                }
            }
        } catch (t: Throwable) {
            NhdApiLogger.stage("SUBTITLE", "loadBestSubtitles fetch lỗi", t)
        }

        // 1) NHD Player subs (ưu tiên bản .vtt thật từ cache.vdrk.site rồi đến #file.srt từ subs5.strem.io)
        val nhdSnapshot = synchronized(collectedNhd) { ArrayList(collectedNhd) }
        val nhdVi = nhdSnapshot.filter { it.lang == "vi" && seen.add(it.url.lowercase()) }
            .take(NhdApiConfig.MAX_SUBS_VI)
        if (nhdVi.isNotEmpty()) {
            nhdVi.forEach { emit(makeSubtitleFile("Vietnamese (NHD)", it.url)) }
        } else {
            val nhdEn = nhdSnapshot.filter { it.lang == "en" && seen.add(it.url.lowercase()) }
                .take(NhdApiConfig.MAX_SUBS_EN_FALLBACK)
            nhdEn.forEach { emit(makeSubtitleFile("English (NHD)", it.url)) }
        }

        serverSubs.take(6).forEach { s ->
            val fixed = appendSubExtFragment(s.url, "srt")
            if (fixed.startsWith("http") && seen.add(fixed.lowercase())) {
                emit(makeSubtitleFile(s.lang, fixed))
            }
        }

        // 2) Nguồn phụ đề ngoài (Public trước, API Key sau)
        val extSnapshot = synchronized(collectedExt) { ArrayList(collectedExt) }
        val deduped = extSnapshot.filter { it.url.startsWith("http") && seen.add(it.url.lowercase()) }
        val viPicked = deduped.filter { it.lang == "vi" }
            .sortedBy { if (it.tier == "public") 0 else 1 }
            .take(NhdApiConfig.MAX_SUBS_VI)

        if (viPicked.isNotEmpty()) {
            viPicked.forEach { emit(makeSubtitleFile("Vietnamese (${it.source})", it.url)) }
            NhdApiLogger.stage("SUBTITLE", "Chọn thêm ${viPicked.size} sub VI: ${viPicked.joinToString { it.source + ":" + it.tier }}")
            return@withContext
        }

        val enPicked = deduped.filter { it.lang == "en" }
            .sortedBy { if (it.tier == "public") 0 else 1 }
            .take(NhdApiConfig.MAX_SUBS_EN_FALLBACK)
        enPicked.forEach { emit(makeSubtitleFile("English (${it.source})", it.url)) }
        NhdApiLogger.stage("SUBTITLE", "Nguồn ngoài không có VI -> fallback ${enPicked.size} sub EN: ${enPicked.joinToString { it.source + ":" + it.tier }}")
    }

    private suspend fun fetchWyzie(tmdbId: String?, imdbId: String?, season: Int?, episode: Int?, apiKey: String, tier: String): List<SubCandidate> = runCatching {
        val id = imdbId?.takeIf { it.startsWith("tt") } ?: tmdbId ?: return emptyList()
        val base = if (apiKey.isNotBlank()) NhdApiConfig.WYZIE_KEY_API else NhdApiConfig.WYZIE_PUBLIC_API
        val sb = StringBuilder("$base?id=${URLEncoder.encode(id, "UTF-8")}&language=vi,en&format=srt,vtt&limit=10")
        if (season != null && episode != null) sb.append("&season=$season&episode=$episode")
        if (apiKey.isNotBlank()) sb.append("&key=${URLEncoder.encode(apiKey, "UTF-8")}")
        val req = Request.Builder().url(sb.toString()).header("User-Agent", CloudflareHelper.defaultUserAgent).build()
        val (code, bodyText) = executeCancellable(req)
        if (code !in 200..299) {
            NhdApiLogger.stage("SUBTITLE", "Wyzie ($tier) HTTP $code")
            return emptyList()
        }
        val root = mapper.readTree(bodyText)
        val out = ArrayList<SubCandidate>()
        if (root.isArray) {
            for (item in root) {
                val u = item.path("url").asText("")
                val l = item.path("language").asText("").lowercase()
                val fmt = item.path("format").asText("srt")
                val lang = when { l.startsWith("vi") -> "vi"; l.startsWith("en") -> "en"; else -> "" }
                if (u.startsWith("http") && lang.isNotBlank()) {
                    out.add(SubCandidate(lang, item.path("display").asText("Wyzie"), appendSubExtFragment(u, fmt), "Wyzie", tier))
                }
            }
        }
        NhdApiLogger.stage("SUBTITLE", "Wyzie ($tier) trả ${out.size} sub (vi=${out.count { it.lang == "vi" }} en=${out.count { it.lang == "en" }})")
        out
    }.onFailure { NhdApiLogger.stage("SUBTITLE", "Wyzie ($tier) lỗi", it) }.getOrDefault(emptyList())

    private suspend fun fetchOpenSubStremio(imdbId: String?, season: Int?, episode: Int?): List<SubCandidate> = runCatching {
        val imdb = imdbId?.takeIf { it.startsWith("tt") } ?: return emptyList()
        val url = if (season != null && episode != null) {
            "${NhdApiConfig.OPENSUBS_STREMIO_PUBLIC}/series/$imdb:$season:$episode.json"
        } else {
            "${NhdApiConfig.OPENSUBS_STREMIO_PUBLIC}/movie/$imdb.json"
        }
        val req = Request.Builder().url(url).header("User-Agent", CloudflareHelper.defaultUserAgent).build()
        val (code, bodyText) = executeCancellable(req)
        if (code !in 200..299) {
            NhdApiLogger.stage("SUBTITLE", "OpenSub v3 HTTP $code")
            return emptyList()
        }
        val text = bodyText.trim()
        if (!text.startsWith("{")) return emptyList()
        val subs = mapper.readTree(text).path("subtitles")
        val viList = ArrayList<SubCandidate>()
        val enList = ArrayList<SubCandidate>()
        if (subs.isArray) {
            for (node in subs) {
                val u = node.path("url").asText("").trim()
                if (!u.startsWith("http")) continue
                val c = node.path("lang").asText("").lowercase()
                val rel = node.path("releaseGroup").asText("").ifBlank { node.path("movieReleaseName").asText("") }.trim()
                val finalUrl = appendSubExtFragment(u, "srt", "opensub")
                when {
                    (c == "vie" || c.startsWith("vi")) && viList.size < 5 -> viList.add(SubCandidate("vi", rel.ifBlank { "OpenSub v3" }, finalUrl, "OpenSub", "public"))
                    (c == "eng" || c.startsWith("en")) && enList.size < 5 -> enList.add(SubCandidate("en", rel.ifBlank { "OpenSub v3" }, finalUrl, "OpenSub", "public"))
                }
            }
        }
        NhdApiLogger.stage("SUBTITLE", "OpenSub v3 (public) vi=${viList.size} en=${enList.size}")
        viList + enList
    }.onFailure { NhdApiLogger.stage("SUBTITLE", "OpenSub v3 lỗi", it) }.getOrDefault(emptyList())

    private suspend fun fetchOpenSubRestLegacy(imdbId: String?, season: Int?, episode: Int?): List<SubCandidate> = runCatching {
        val rawNum = imdbId?.removePrefix("tt") ?: return emptyList()
        val cleanId = rawNum.trimStart('0').ifEmpty { rawNum }
        if (!cleanId.all(Char::isDigit)) return emptyList()
        val out = ArrayList<SubCandidate>()
        coroutineScope {
            val pairResults = listOf("vie" to "vi", "eng" to "en").map { (iso3, iso2) ->
                async {
                    val url = if (season != null && episode != null) {
                        "${NhdApiConfig.OPENSUBS_REST_LEGACY}/episode-$episode/imdbid-$cleanId/season-$season/sublanguageid-$iso3"
                    } else {
                        "${NhdApiConfig.OPENSUBS_REST_LEGACY}/imdbid-$cleanId/sublanguageid-$iso3"
                    }
                    val req = Request.Builder().url(url)
                        .header("User-Agent", REST_OS_UA)
                        .header("X-User-Agent", REST_OS_UA)
                        .build()
                    val (code, bodyText) = executeCancellable(req)
                    if (code !in 200..299) {
                        NhdApiLogger.stage("SUBTITLE", "OpenSub REST ($iso3) HTTP $code")
                        return@async emptyList<SubCandidate>()
                    }
                    val text = bodyText.trim()
                    if (!text.startsWith("[")) return@async emptyList<SubCandidate>()
                    val arr = mapper.readTree(text)
                    val langOut = ArrayList<SubCandidate>()
                    if (arr.isArray) {
                        val items = ArrayList<JsonNode>()
                        for (node in arr) items.add(node)
                        items.sortedBy { n ->
                            when (n.path("SubFormat").asText("").lowercase()) { "srt", "vtt" -> 0; else -> 1 }
                        }.take(5).forEach { node ->
                            val rawLink = node.path("SubDownloadLink").asText("").trim()
                            if (!rawLink.startsWith("http")) return@forEach
                            val directLink = rawLink
                                .replace("/filead/", "/subencoding-utf8/filead/")
                                .replace("/file/", "/subencoding-utf8/file/")
                                .removeSuffix(".gz")
                            val fmt = node.path("SubFormat").asText("srt")
                            val rel = node.path("MovieReleaseName").asText("OpenSub REST").trim()
                            langOut.add(SubCandidate(iso2, rel, appendSubExtFragment(directLink, fmt, "opensub"), "OpenSubRest", "public"))
                        }
                    }
                    langOut
                }
            }.awaitAll().flatten()
            out.addAll(pairResults)
        }
        NhdApiLogger.stage("SUBTITLE", "OpenSub REST trả ${out.size} sub (vi=${out.count { it.lang == "vi" }} en=${out.count { it.lang == "en" }})")
        out
    }.onFailure { NhdApiLogger.stage("SUBTITLE", "OpenSub REST lỗi", it) }.getOrDefault(emptyList())

    private suspend fun fetchOpenSubOfficial(tmdbId: String?, imdbId: String?, season: Int?, episode: Int?, apiKey: String, bearer: String): List<SubCandidate> = runCatching {
        val sb = StringBuilder("${NhdApiConfig.OPENSUBS_API}?languages=vi,en")
        when {
            !imdbId.isNullOrBlank() -> sb.append("&imdb_id=${imdbId.removePrefix("tt")}")
            !tmdbId.isNullOrBlank() -> sb.append("&tmdb_id=$tmdbId")
            else -> return emptyList()
        }
        if (season != null && episode != null) sb.append("&season_number=$season&episode_number=$episode")
        val rb = Request.Builder().url(sb.toString())
            .header("Api-Key", apiKey)
            .header("User-Agent", NhdApiConfig.OPENSUBTITLES_USER_AGENT)
            .header("Accept", "application/json")
        if (bearer.isNotBlank()) rb.header("Authorization", "Bearer $bearer")
        val (code, bodyText) = executeCancellable(rb.build())
        if (code !in 200..299) {
            NhdApiLogger.stage("SUBTITLE", "OpenSub v1 HTTP $code")
            return emptyList()
        }
        val data = mapper.readTree(bodyText).path("data")
        val candidates = ArrayList<Triple<String, String, Long>>()
        if (data.isArray) {
            for (item in data) {
                val attr = item.path("attributes")
                val c = attr.path("language").asText("").lowercase()
                val lang = when { c.startsWith("vi") -> "vi"; c.startsWith("en") -> "en"; else -> "" }
                val fileId = attr.path("files").firstOrNull()?.path("file_id")?.asLong(0L) ?: 0L
                if (lang.isNotBlank() && fileId > 0L) {
                    candidates.add(Triple(lang, attr.path("release").asText("OpenSub v1"), fileId))
                }
            }
        }
        // Giới hạn tối đa 2 file (ưu tiên VI) để tránh gọi tuần tự kéo dài 40-50s như log trước
        val viPicked = candidates.filter { it.first == "vi" }.take(2)
        val targets = if (viPicked.isNotEmpty()) viPicked else candidates.filter { it.first == "en" }.take(2)
        val out = ArrayList<SubCandidate>()
        coroutineScope {
            targets.map { (lang, rel, fileId) ->
                async {
                    resolveOpenSubDownloadUrl(fileId, apiKey, bearer)?.let { dl ->
                        SubCandidate(lang, rel, appendSubExtFragment(dl, "srt", "opensub"), "OpenSub", "apikey")
                    }
                }
            }.awaitAll().filterNotNull().let { out.addAll(it) }
        }
        NhdApiLogger.stage("SUBTITLE", "OpenSub v1 (apikey) trả ${out.size} sub")
        out
    }.onFailure { NhdApiLogger.stage("SUBTITLE", "OpenSub v1 lỗi", it) }.getOrDefault(emptyList())

    private suspend fun resolveOpenSubDownloadUrl(fileId: Long, apiKey: String, bearer: String): String? = runCatching {
        val body = """{"file_id":$fileId,"sub_format":"srt"}""".toRequestBody("application/json; charset=utf-8".toMediaType())
        val rb = Request.Builder().url(NhdApiConfig.OPENSUBS_DL_API).post(body)
            .header("Api-Key", apiKey)
            .header("User-Agent", NhdApiConfig.OPENSUBTITLES_USER_AGENT)
        if (bearer.isNotBlank()) rb.header("Authorization", "Bearer $bearer")
        val (code, bodyText) = executeCancellable(rb.build())
        if (code !in 200..299) {
            NhdApiLogger.stage("SUBTITLE", "OpenSub v1 download HTTP $code")
            return null
        }
        mapper.readTree(bodyText).path("link").asText("").takeIf { it.isNotBlank() }
    }.getOrNull()

    private suspend fun fetchSubDl(tmdbId: String?, imdbId: String?, isTv: Boolean, season: Int?, episode: Int?, apiKey: String): List<SubCandidate> = runCatching {
        val encKey = URLEncoder.encode(apiKey, "UTF-8")
        val idParam = when {
            !imdbId.isNullOrBlank() && imdbId.startsWith("tt") -> "imdb_id=${URLEncoder.encode(imdbId, "UTF-8")}"
            !tmdbId.isNullOrBlank() -> "tmdb_id=$tmdbId"
            else -> return emptyList()
        }
        val queryUrl = if (isTv) {
            "${NhdApiConfig.SUBDL_API}?api_key=$encKey&$idParam&type=tv&season_number=${season ?: 1}&episode_number=${episode ?: 1}&languages=VI,EN"
        } else {
            "${NhdApiConfig.SUBDL_API}?api_key=$encKey&$idParam&type=movie&languages=VI,EN"
        }
        val req = Request.Builder().url(queryUrl)
            .header("User-Agent", CloudflareHelper.defaultUserAgent)
            .header("Accept", "application/json")
            .build()
        val (code, bodyText) = executeCancellable(req)
        if (code !in 200..299) {
            NhdApiLogger.stage("SUBTITLE", "SubDL HTTP $code: ${bodyText.take(120)}")
            return emptyList()
        }
        val json = mapper.readTree(bodyText)
        if (!json.path("status").asBoolean(false)) {
            NhdApiLogger.stage("SUBTITLE", "SubDL status=false: ${json.path("error").asText()}")
            return emptyList()
        }
        val subs = json.path("subtitles")
        if (!subs.isArray) return emptyList()

        val viItems = ArrayList<JsonNode>()
        val enItems = ArrayList<JsonNode>()
        for (item in subs) {
            // SubDL API v1 dùng field "language" (fallback "lang" nếu có)
            val l = item.path("language").asText("").ifBlank { item.path("lang").asText("") }.lowercase()
            when {
                l.contains("vietnam") || l == "vi" || l == "vie" -> viItems.add(item)
                l.contains("english") || l == "en" || l == "eng" -> enItems.add(item)
            }
        }

        // Ưu tiên bản không Hearing Impaired (hi == false)
        val sortedVi = viItems.sortedBy { if (it.path("hi").asBoolean(false)) 1 else 0 }.take(5)
        val sortedEn = enItems.sortedBy { if (it.path("hi").asBoolean(false)) 1 else 0 }.take(5)
        val out = ArrayList<SubCandidate>()
        var proxiedCount = 0

        for ((langCode, list) in listOf("vi" to sortedVi, "en" to sortedEn)) {
            for (item in list) {
                val rawPath = item.path("url").asText("").trim()
                if (rawPath.isBlank()) continue
                val fullUrl = when {
                    rawPath.startsWith("http", ignoreCase = true) -> rawPath
                    rawPath.startsWith("/") -> "${NhdApiConfig.SUBDL_DL}$rawPath"
                    else -> "${NhdApiConfig.SUBDL_DL}/$rawPath"
                }
                val finalUrl = if (fullUrl.substringBefore("?").lowercase().endsWith(".zip") || !fullUrl.lowercase().contains(".srt") && !fullUrl.lowercase().contains(".vtt")) {
                    proxiedCount++
                    SubdlLoopbackProxy.register(fullUrl, isTv, season, episode, CloudflareHelper.defaultUserAgent) ?: continue
                } else {
                    appendSubExtFragment(fullUrl, "srt")
                }
                val rel = item.path("release_name").asText("").ifBlank { item.path("name").asText("SubDL") }.trim()
                out.add(SubCandidate(langCode, rel, finalUrl, "SubDL", "apikey"))
            }
        }
        NhdApiLogger.stage("SUBTITLE", "SubDL trả ${out.size} sub (vi=${out.count { it.lang == "vi" }} en=${out.count { it.lang == "en" }} proxyZip=$proxiedCount)")
        out
    }.onFailure { NhdApiLogger.stage("SUBTITLE", "SubDL lỗi", it) }.getOrDefault(emptyList())
}
