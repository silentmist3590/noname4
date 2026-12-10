package com.lagradost.cloudstream3.plugins.codespecters

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

private object SubDlZipProxy {
    private data class CachedSub(val contentType: String, val bytes: ByteArray)

    private val pool = Executors.newCachedThreadPool()
    private val entries = ConcurrentHashMap<String, CachedSub>()
    private val counter = AtomicLong(1L)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    @Synchronized
    private fun ensureStarted(): String {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && port > 0) {
            return "http://127.0.0.1:$port"
        }
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        pool.execute {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                pool.execute { handle(client) }
            }
        }
        return "http://127.0.0.1:$port"
    }

    fun register(ext: String, bytes: ByteArray): String {
        val base = ensureStarted()
        val id = "${counter.getAndIncrement()}.$ext"
        val ct = if (ext.equals("vtt", true)) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
        entries[id] = CachedSub(ct, bytes)
        return "$base/sub/$id"
    }

    private fun handle(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 10_000
            val reader = BufferedInputStream(sock.getInputStream()).bufferedReader(Charsets.UTF_8)
            val reqLine = reader.readLine() ?: return
            val path = reqLine.split(" ").getOrNull(1) ?: "/"
            val id = path.substringAfter("/sub/", "").substringBefore("?")
            val item = entries[id]
            val out = sock.getOutputStream()
            if (item == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            } else {
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: ${item.contentType}\r\nContent-Length: ${item.bytes.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.UTF_8))
                out.write(item.bytes)
            }
            out.flush()
        }
    }
}

object SubtitleApiBridge {
    private const val LANGUAGES = "vi,en"
    private const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"

    suspend fun fetchExternalSubtitles(
        tmdbOrImdbId: String,
        season: Int? = null,
        episode: Int? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        onError: (String, Throwable) -> Unit
    ) {
        fetchOpenSubtitles(tmdbOrImdbId, season, episode, subtitleCallback, onError)
        fetchSubDl(tmdbOrImdbId, season, episode, subtitleCallback, onError)
    }

    private suspend fun fetchOpenSubtitles(
        id: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        onError: (String, Throwable) -> Unit
    ) {
        if (OPENSUBTITLES_API_KEY.isBlank()) return
        try {
            val isImdb = id.startsWith("tt")
            val queryParam = if (isImdb) "imdb_id=${id.removePrefix("tt")}" else "tmdb_id=$id"
            val epSuffix = if (season != null && episode != null) "&season_number=$season&episode_number=$episode" else ""
            val url = "https://api.opensubtitles.com/api/v1/subtitles?$queryParam&languages=$LANGUAGES$epSuffix"
            val headers = mapOf(
                "Api-Key" to OPENSUBTITLES_API_KEY,
                "User-Agent" to "CS4Plugin v1.0",
                "Accept" to "application/json"
            )
            val bodyText = app.get(url, headers = headers, timeout = 10L).text
            val json = JSONObject(bodyText)
            val data = json.optJSONArray("data") ?: return
            for (i in 0 until minOf(data.length(), 8)) {
                val attrs = data.getJSONObject(i).optJSONObject("attributes") ?: continue
                val lang = attrs.optString("language", "en")
                val release = attrs.optString("release", "OpenSub #${i + 1}")
                val files = attrs.optJSONArray("files")
                val fileId = files?.optJSONObject(0)?.optString("file_id") ?: continue
                val dlBody = "{\"file_id\":$fileId}"
                val dlRes = app.post(
                    "https://api.opensubtitles.com/api/v1/download",
                    headers = headers + ("Content-Type" to "application/json"),
                    requestBody = dlBody.toRequestBody("application/json".toMediaType()),
                    timeout = 8L
                ).text
                val link = JSONObject(dlRes).optString("link")
                if (link.isNotBlank()) {
                    subtitleCallback.invoke(SubtitleFile("OpenSub [$lang] $release", link))
                }
            }
        } catch (t: Throwable) {
            if (t.javaClass.name.contains("CancellationException")) throw t
            onError("OpenSubtitles", t)
        }
    }

    private suspend fun fetchSubDl(
        id: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        onError: (String, Throwable) -> Unit
    ) {
        if (SUBDL_API_KEY.isBlank()) return
        try {
            val isImdb = id.startsWith("tt")
            val idParam = if (isImdb) "imdb_id=$id" else "tmdb_id=$id"
            val epSuffix = if (season != null && episode != null) "&type=tv&season_number=$season&episode_number=$episode" else "&type=movie"
            val url = "https://api.subdl.com/api/v1/subtitles?api_key=$SUBDL_API_KEY&$idParam&languages=$LANGUAGES$epSuffix"
            val bodyText = app.get(url, timeout = 10L).text
            val json = JSONObject(bodyText)
            val subs = json.optJSONArray("subtitles") ?: return
            for (i in 0 until minOf(subs.length(), 8)) {
                val item = subs.getJSONObject(i)
                val lang = item.optString("lang", "en")
                val release = item.optString("release_name", "SubDL #${i + 1}")
                val rawUrl = item.optString("url")
                if (rawUrl.isNotBlank()) {
                    val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "https://dl.subdl.com$rawUrl"
                    val servedUrl = extractSubDlIfZip(fullUrl) ?: fullUrl
                    subtitleCallback.invoke(SubtitleFile("SubDL [$lang] $release", servedUrl))
                }
            }
        } catch (t: Throwable) {
            if (t.javaClass.name.contains("CancellationException")) throw t
            onError("SubDL", t)
        }
    }

    private suspend fun extractSubDlIfZip(downloadUrl: String): String? {
        return runCatching {
            val rawBytes = app.get(downloadUrl, timeout = 8L).body.bytes()
            if (rawBytes.size >= 2 && rawBytes[0] == 'P'.code.toByte() && rawBytes[1] == 'K'.code.toByte()) {
                var foundUrl: String? = null
                ZipInputStream(ByteArrayInputStream(rawBytes)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (!entry.isDirectory) {
                            val name = entry.name.lowercase()
                            val ext = when {
                                name.endsWith(".vtt") -> "vtt"
                                name.endsWith(".srt") -> "srt"
                                name.endsWith(".ass") -> "ass"
                                else -> ""
                            }
                            if (ext.isNotEmpty()) {
                                val subBytes = zis.readBytes()
                                if (subBytes.isNotEmpty()) {
                                    foundUrl = SubDlZipProxy.register(ext, subBytes)
                                    break
                                }
                            }
                        }
                    }
                }
                foundUrl
            } else {
                downloadUrl
            }
        }.getOrNull()
    }
}
