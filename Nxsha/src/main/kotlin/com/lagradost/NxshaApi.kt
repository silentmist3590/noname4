package com.lagradost

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

object NxshaApi {
    private const val TAG = "API"
    private val FALLBACK_RE = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4)[^\s"'<>\\]*""")
    private const val SALT_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

    data class ServerInfo(
        val id: String,
        val name: String,
        val scraper: String,
        val priority: Int = Int.MAX_VALUE
    )

    data class MediaSource(
        val provider: String,
        val displayName: String,
        val url: String,
        val label: String = "",
        val type: String = "",
        val headers: Map<String, String> = emptyMap()
    )

    private fun providerOf(serverName: String): String =
        serverName.substringBefore(" - ").substringBefore("-[").trim().lowercase()

    private fun randomSalt(len: Int = 10): String =
        (1..len).map { SALT_CHARS.random() }.joinToString("")

    private fun apiHeaders(id: String, type: String, season: Int?, episode: Int?): Map<String, String> {
        val embedRef = if (type == "tv") {
            "${NxshaConfig.SITE}/embed/tv/$id/${season ?: 1}/${episode ?: 1}?autoplay=true&sub=en"
        } else {
            "${NxshaConfig.SITE}/embed/movie/$id?autoplay=true&sub=en"
        }
        return mapOf(
            "Referer" to embedRef,
            "Accept" to "*/*",
            "Sec-Fetch-Site" to "same-origin",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Dest" to "empty"
        )
    }

    private suspend fun fetchImdbId(id: String, isTv: Boolean): String = try {
        val path = if (isTv) "tv" else "movie"
        val url = "${NxshaConfig.TMDB_API}/$path/$id/external_ids?api_key=${NxshaConfig.TMDB_KEY}"
        withTimeoutOrNull(8_000L) {
            JSONObject(app.get(url).text).optString("imdb_id")
        }.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ""
    }

    private fun parseHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k).trim()
            if (k.isNotBlank() && v.isNotBlank()) map[k] = v
        }
        return map
    }

    private suspend fun decryptHash(hash: String): NxshaCrypto.DecryptResult {
        var dec = NxshaCrypto.decryptWithFallback(hash)
        if (dec.plain == null && dec.badDecrypt) {
            if (NxshaCrypto.refreshRemotePassphrase()) {
                dec = NxshaCrypto.decryptWithFallback(hash)
            }
        }
        return dec
    }

    private suspend fun fetchServers(
        tmdbInt: Int,
        imdb: String,
        type: String,
        season: Int,
        episode: Int,
        headers: Map<String, String>
    ): List<ServerInfo> {
        val fallback = NxshaConfig.SERVERS.mapIndexed { idx, s ->
            val slug = providerOf(s)
            ServerInfo(id = "cfg-$idx", name = s, scraper = slug, priority = idx)
        }
        return try {
            val payload = JSONObject().apply {
                put("tmdbId", tmdbInt)
                put("imdb_id", imdb)
                put("type", type)
                put("season", season)
                put("episode", episode)
                put("_req_ts", System.currentTimeMillis())
                put("_req_salt", randomSalt())
            }.toString()
            val q = NxshaCrypto.encrypt(payload)
            val body = withTimeoutOrNull(10_000L) {
                app.get("${NxshaConfig.SITE}/api/servers?q=$q", headers = headers).text
            } ?: return fallback

            val hash = runCatching { JSONObject(body).optString("_hash") }.getOrDefault("")
            val plain = if (hash.isNotBlank()) decryptHash(hash).plain else body
            if (plain.isNullOrBlank()) return fallback

            val arr = runCatching { JSONObject(plain).optJSONArray("servers") }.getOrNull() ?: return fallback
            val list = mutableListOf<ServerInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (!o.optBoolean("enabled", true)) continue
                if (o.optBoolean("disabled", false)) continue
                if (!o.optBoolean("web_support", true)) continue
                val scraper = o.optString("scraper").trim()
                if (scraper.isBlank() || scraper.equals("showbox-online", ignoreCase = true)) continue
                val name = o.optString("name").trim().ifBlank { scraper }
                val id = o.optString("id").trim().ifBlank { scraper }
                val prio = o.optString("high_priority").toIntOrNull() ?: Int.MAX_VALUE
                list.add(ServerInfo(id = id, name = name, scraper = scraper, priority = prio))
            }
            if (list.isEmpty()) fallback else list.sortedBy { it.priority }.take(NxshaConfig.MAX_SERVERS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.w(TAG, "Lấy /api/servers lỗi, dùng danh sách dự phòng: ${e.message}")
            fallback
        }
    }

    private fun parseSourcesFromPlain(server: ServerInfo, plain: String): List<MediaSource> {
        val found = mutableListOf<MediaSource>()
        val json = try { JSONObject(plain) } catch (_: Exception) { null }
        val arr = json?.optJSONArray("sources")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optBoolean("isEmbed", false)) continue
                val u = item.optString("url").trim()
                if (!u.startsWith("http", ignoreCase = true)) continue
                val label = item.optString("label")
                    .ifBlank { item.optString("quality") }
                    .trim()
                val srcType = item.optString("type").trim().lowercase()
                val hdrs = parseHeaders(item.optJSONObject("headers"))
                found.add(MediaSource(server.scraper, server.name, u, label, srcType, hdrs))
            }
        } else {
            FALLBACK_RE.findAll(plain.replace("\\/", "/")).forEach { m ->
                found.add(MediaSource(server.scraper, server.name, m.value))
            }
        }
        return found
    }

    /** Trả về danh sách nguồn phát từ tất cả server động (/api/servers) kèm metadata */
    suspend fun fetchMediaSources(id: String, isTv: Boolean, season: Int?, episode: Int?): List<MediaSource> {
        val type = if (isTv) "tv" else "movie"
        val tmdbInt = id.toIntOrNull() ?: return emptyList()
        val sNum = season ?: 1
        val eNum = episode ?: 1
        val imdb = fetchImdbId(id, isTv)
        val headers = apiHeaders(id, type, sNum, eNum)

        val servers = fetchServers(tmdbInt, imdb, type, sNum, eNum, headers)
        NxshaLogger.i(TAG, "Bắt đầu quét ${servers.size} server")

        val sem = Semaphore(NxshaConfig.API_CONCURRENCY)
        val badDecryptCount = AtomicInteger(0)

        val results = coroutineScope {
            servers.map { server ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        fetchProvider(server, tmdbInt, imdb, type, sNum, eNum, headers, badDecryptCount)
                    }
                }
            }.awaitAll().flatten()
        }

        val deduped = results.distinctBy { it.url }
        if (deduped.isEmpty() && badDecryptCount.get() >= 3) {
            NxshaLogger.w(TAG, "Nhiều server lỗi giải mã _hash -> chuyển sang WebView dự phòng")
        }
        NxshaLogger.i(TAG, "API tổng cộng ${deduped.size} nguồn từ ${servers.size} server")
        return deduped
    }

    /** Gọi API phụ đề chính thức của nxsha.space (/api/subtitles?q=...) */
    suspend fun fetchSubtitlesJson(tmdbId: String, isTv: Boolean, season: Int?, episode: Int?): List<Triple<String, String, String>> {
        val tmdbInt = tmdbId.toIntOrNull() ?: return emptyList()
        val type = if (isTv) "tv" else "movie"
        val sNum = season ?: 1
        val eNum = episode ?: 1
        val headers = apiHeaders(tmdbId, type, sNum, eNum)
        val payload = JSONObject().apply {
            put("tmdbId", tmdbInt)
            put("type", type)
            put("season", sNum)
            put("episode", eNum)
            put("_req_ts", System.currentTimeMillis())
            put("_req_salt", randomSalt())
        }.toString()
        val q = NxshaCrypto.encrypt(payload)
        val body = withTimeoutOrNull(NxshaConfig.PROVIDER_TIMEOUT_MS) {
            app.get("${NxshaConfig.SITE}/api/subtitles?q=$q", headers = headers).text
        } ?: return emptyList()

        val hash = runCatching { JSONObject(body).optString("_hash") }.getOrDefault("")
        val plain = if (hash.isNotBlank()) decryptHash(hash).plain else body
        if (plain.isNullOrBlank()) return emptyList()

        val arr = runCatching { JSONObject(plain).optJSONArray("subtitles") }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Triple<String, String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val uri = o.optString("uri").trim()
            if (!uri.startsWith("http", ignoreCase = true)) continue
            val lang = o.optString("language").trim()
            val title = o.optString("title").trim().ifBlank { lang }
            out.add(Triple(lang, title, uri))
        }
        return out
    }

    private suspend fun fetchProvider(
        server: ServerInfo,
        tmdbInt: Int,
        imdb: String,
        type: String,
        season: Int,
        episode: Int,
        headers: Map<String, String>,
        badDecryptCount: AtomicInteger
    ): List<MediaSource> {
        if (badDecryptCount.get() >= 3) return emptyList()
        return try {
            val payload = JSONObject().apply {
                put("ex_lang", false)
                put("provider", server.scraper)
                put("tmdbId", tmdbInt)
                put("imdb_id", imdb)
                put("type", type)
                put("season", season)
                put("episode", episode)
                put("_req_ts", System.currentTimeMillis())
                put("_req_salt", randomSalt())
            }.toString()
            val q = NxshaCrypto.encrypt(payload)

            val body = withTimeoutOrNull(NxshaConfig.PROVIDER_TIMEOUT_MS) {
                app.get("${NxshaConfig.SITE}/api/sources?q=$q", headers = headers).text
            } ?: run {
                NxshaLogger.w(TAG, "${server.name}: quá thời gian")
                return emptyList()
            }

            val root = runCatching { JSONObject(body) }.getOrNull()
            val hash = root?.optString("_hash").orEmpty()
            val plain = if (hash.isBlank()) {
                val direct = parseSourcesFromPlain(server, body)
                if (direct.isNotEmpty()) {
                    NxshaLogger.i(TAG, "${server.name}: ${direct.size} link (không mã hóa)")
                    return direct
                }
                NxshaLogger.w(TAG, "${server.name}: phản hồi không có _hash: ${body.take(200)}")
                return emptyList()
            } else {
                val dec = decryptHash(hash)
                if (dec.plain == null) {
                    if (dec.badDecrypt) badDecryptCount.incrementAndGet()
                    NxshaLogger.w(TAG, "${server.name}: không giải mã được phản hồi")
                    return emptyList()
                }
                dec.plain
            }

            val found = parseSourcesFromPlain(server, plain)
            val err = runCatching { JSONObject(plain).optString("error") }.getOrDefault("")
            NxshaLogger.i(TAG, "${server.name}: ${found.size} link" + if (err.isNotBlank()) " (lỗi: $err)" else "")
            found
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.w(TAG, "${server.name} lỗi: ${e.message}")
            emptyList()
        }
    }
}
