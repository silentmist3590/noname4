package com.lagradost

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

object NxshaApi {
    private const val TAG = "API"
    private val FALLBACK_RE = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mpd)[^\s"'<>\\]*""")
    private const val SALT_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

    private fun providerOf(serverName: String): String =
        serverName.substringBefore(" - ").substringBefore("-[").trim().lowercase()

    private fun randomSalt(len: Int = 10): String =
        (1..len).map { SALT_CHARS.random() }.joinToString("")

    private suspend fun fetchImdbId(id: String, isTv: Boolean): String = try {
        val path = if (isTv) "tv" else "movie"
        val url = "${NxshaConfig.TMDB_API}/$path/$id/external_ids?api_key=${NxshaConfig.TMDB_KEY}"
        JSONObject(app.get(url).text).optString("imdb_id")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ""
    }

    /** Trả về danh sách URL m3u8 hoặc mpd từ tất cả provider */
    suspend fun fetchMedia(id: String, isTv: Boolean, season: Int?, episode: Int?): Set<String> {
        val type = if (isTv) "tv" else "movie"
        val tmdbInt = id.toIntOrNull() ?: return emptySet()
        val imdb = fetchImdbId(id, isTv)
        val referer = "${NxshaConfig.SITE}/embed/$type/$id"
        val media = LinkedHashSet<String>()

        for (server in NxshaConfig.SERVERS.take(NxshaConfig.MAX_SERVERS)) {
            val provider = providerOf(server)
            try {
                val payload = JSONObject().apply {
                    put("ex_lang", false)
                    put("provider", provider)
                    put("tmdbId", tmdbInt)
                    put("imdb_id", imdb)
                    put("type", type)
                    put("season", season ?: 1)
                    put("episode", episode ?: 1)
                    put("_req_ts", System.currentTimeMillis())
                    put("_req_salt", randomSalt())
                }.toString()
                val q = NxshaCrypto.encrypt(payload)

                val body = app.get("${NxshaConfig.SITE}/api/sources?q=$q", referer = referer).text
                val hash = JSONObject(body).optString("_hash")
                if (hash.isBlank()) {
                    NxshaLogger.w(TAG, "$provider: phản hồi không có _hash: ${body.take(200)}")
                    continue
                }
                val plain = NxshaCrypto.decrypt(hash)
                if (plain == null) {
                    NxshaLogger.w(TAG, "$provider: không giải mã được phản hồi")
                    continue
                }

                val found = LinkedHashSet<String>()
                val json = try { JSONObject(plain) } catch (e: Exception) { null }
                val arr = json?.optJSONArray("sources")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val u = arr.optJSONObject(i)?.optString("url").orEmpty()
                        if (u.startsWith("http")) found.add(u)
                    }
                } else {
                    FALLBACK_RE.findAll(plain.replace("\\/", "/")).forEach { found.add(it.value) }
                }

                val err = json?.optString("error").orEmpty()
                NxshaLogger.i(TAG, "$provider: ${found.size} link" + if (err.isNotBlank()) " (lỗi: $err)" else "")
                media.addAll(found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NxshaLogger.w(TAG, "$provider lỗi: ${e.message}")
            }
        }
        NxshaLogger.i(TAG, "API tổng cộng ${media.size} link")
        return media
    }
}
