package com.lagradost

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

object NxshaApi {
    private const val TAG = "API"
    private val M3U8_RE = Regex("""https?://[^\s"'<>\\]+?\.m3u8[^\s"'<>\\]*""")
    private const val SALT_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

    // "Mahalala - [Multi-Lang]" -> "mahalala", "Multi-bill-[Multi-Lang]" -> "multi-bill" (suy đoán, cần kiểm chứng qua log)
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
                NxshaLogger.i(TAG, "$provider giải mã được (${plain.length} ký tự): ${plain.take(600)}")

                val clean = plain.replace("\\/", "/").replace("\\u0026", "&")
                val found = M3U8_RE.findAll(clean).map { it.value }.toList()
                NxshaLogger.i(TAG, "$provider: ${found.size} link m3u8")
                media.addAll(found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NxshaLogger.w(TAG, "$provider lỗi: ${e.message}")
            }
        }
        NxshaLogger.i(TAG, "API tổng cộng ${media.size} link m3u8")
        return media
    }
}
