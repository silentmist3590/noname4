package com.lagradost

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

object NxshaApi {
    private const val TAG = "API"
    private val M3U8_RE = Regex("""https?://[^\s"'<>\\]+?\.m3u8[^\s"'<>\\]*""")

    suspend fun fetchMedia(id: String, isTv: Boolean, season: Int?, episode: Int?): Set<String> {
        val type = if (isTv) "tv" else "movie"
        var query = "tmdb_id=$id&type=$type"
        if (isTv && season != null && episode != null) query += "&season=$season&episode=$episode"

        val media = LinkedHashSet<String>()
        for (endpoint in listOf("sources", "servers")) {
            try {
                val body = app.get("${NxshaConfig.SITE}/api/$endpoint?$query", referer = NxshaConfig.SITE + "/").text
                val hash = JSONObject(body).optString("_hash")
                if (hash.isBlank()) {
                    NxshaLogger.w(TAG, "$endpoint không có _hash: ${body.take(200)}")
                    continue
                }
                val plain = NxshaCrypto.decrypt(hash) ?: continue
                NxshaLogger.i(TAG, "$endpoint giải mã được (${plain.length} ký tự): ${plain.take(600)}")
                val clean = plain.replace("\\/", "/").replace("\\u0026", "&")
                M3U8_RE.findAll(clean).forEach { media.add(it.value) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NxshaLogger.w(TAG, "$endpoint lỗi: ${e.message}")
            }
        }
        NxshaLogger.i(TAG, "API tìm được ${media.size} link m3u8")
        return media
    }
}
