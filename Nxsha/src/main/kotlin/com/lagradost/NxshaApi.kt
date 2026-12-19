package com.lagradost

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

object NxshaApi {
    private const val TAG = "API"
    private val FALLBACK_RE = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mpd)[^\s"'<>\\]*""")
    private const val SALT_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

    data class MediaSource(
        val provider: String,
        val url: String,
        val label: String = "",
        val type: String = "",
        val headers: Map<String, String> = emptyMap()
    )

    private fun providerOf(serverName: String): String =
        serverName.substringBefore(" - ").substringBefore("-[").trim().lowercase()

    private fun randomSalt(len: Int = 10): String =
        (1..len).map { SALT_CHARS.random() }.joinToString("")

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

    private fun parseSourcesFromPlain(provider: String, plain: String): List<MediaSource> {
        val found = mutableListOf<MediaSource>()
        val json = try { JSONObject(plain) } catch (_: Exception) { null }
        val arr = json?.optJSONArray("sources")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val u = item.optString("url").trim()
                if (!u.startsWith("http", ignoreCase = true)) continue
                val label = item.optString("label")
                    .ifBlank { item.optString("quality") }
                    .trim()
                val srcType = item.optString("type").trim().lowercase()
                val hdrs = parseHeaders(item.optJSONObject("headers"))
                found.add(MediaSource(provider, u, label, srcType, hdrs))
            }
        } else {
            FALLBACK_RE.findAll(plain.replace("\\/", "/")).forEach { m ->
                found.add(MediaSource(provider, m.value))
            }
        }
        return found
    }

    /** Trả về danh sách nguồn phát kèm metadata (provider, label, type, headers) */
    suspend fun fetchMediaSources(id: String, isTv: Boolean, season: Int?, episode: Int?): List<MediaSource> {
        val type = if (isTv) "tv" else "movie"
        val tmdbInt = id.toIntOrNull() ?: return emptyList()
        val imdb = fetchImdbId(id, isTv)
        val referer = "${NxshaConfig.SITE}/embed/$type/$id"
        val passphraseBroken = AtomicBoolean(false)

        val results = coroutineScope {
            NxshaConfig.SERVERS.take(NxshaConfig.MAX_SERVERS).map { server ->
                val provider = providerOf(server)
                async(Dispatchers.IO) {
                    fetchProvider(provider, tmdbInt, imdb, type, season ?: 1, episode ?: 1, referer, passphraseBroken)
                }
            }.awaitAll().flatten()
        }

        val deduped = results.distinctBy { it.url }
        if (deduped.isEmpty() && passphraseBroken.get()) {
            NxshaLogger.w(TAG, "Không giải mã được _hash phản hồi (passphrase request q có thể khác khóa giải mã _hash hoặc server trả lỗi) -> chuyển sang WebView dự phòng")
        }
        NxshaLogger.i(TAG, "API tổng cộng ${deduped.size} nguồn")
        return deduped
    }

    private suspend fun fetchProvider(
        provider: String,
        tmdbInt: Int,
        imdb: String,
        type: String,
        season: Int,
        episode: Int,
        referer: String,
        passphraseBroken: AtomicBoolean
    ): List<MediaSource> {
        if (passphraseBroken.get()) return emptyList()
        return try {
            val payload = JSONObject().apply {
                put("ex_lang", false)
                put("provider", provider)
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
                app.get("${NxshaConfig.SITE}/api/sources?q=$q", referer = referer).text
            } ?: run {
                NxshaLogger.w(TAG, "$provider: quá thời gian")
                return emptyList()
            }

            val root = runCatching { JSONObject(body) }.getOrNull()
            val hash = root?.optString("_hash").orEmpty()
            val plain = if (hash.isBlank()) {
                // Dự phòng khi API trả trực tiếp JSON sources hoặc link m3u8/mpd không mã hóa
                val direct = parseSourcesFromPlain(provider, body)
                if (direct.isNotEmpty()) {
                    NxshaLogger.i(TAG, "$provider: ${direct.size} link (không mã hóa)")
                    return direct
                }
                NxshaLogger.w(TAG, "$provider: phản hồi không có _hash: ${body.take(200)}")
                return emptyList()
            } else {
                var dec = NxshaCrypto.decryptWithFallback(hash)
                if (dec.plain == null && dec.badDecrypt) {
                    if (NxshaCrypto.refreshRemotePassphrase()) {
                        dec = NxshaCrypto.decryptWithFallback(hash)
                    }
                }
                if (dec.plain == null) {
                    if (dec.badDecrypt) passphraseBroken.set(true)
                    NxshaLogger.w(TAG, "$provider: không giải mã được phản hồi")
                    return emptyList()
                }
                dec.plain
            }

            val found = parseSourcesFromPlain(provider, plain)
            val err = runCatching { JSONObject(plain).optString("error") }.getOrDefault("")
            NxshaLogger.i(TAG, "$provider: ${found.size} link" + if (err.isNotBlank()) " (lỗi: $err)" else "")
            found
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.w(TAG, "$provider lỗi: ${e.message}")
            emptyList()
        }
    }
}
