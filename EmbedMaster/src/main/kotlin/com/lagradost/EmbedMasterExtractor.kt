package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

class EmbedMasterExtractor {
    companion object {
        @Volatile var appContext: Context? = null
        const val UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    }

    suspend fun invoke(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val log = StringBuilder("EmbedMaster Log: $data\n")
        try {
            val id = data.substringAfterLast(":")
            val embedUrl = "https://embedmaster.link/movie/$id?skin=onyx&autoplay=on"
            val headers = mapOf("Referer" to "https://embedmaster.link/", "User-Agent" to UA)

            val html = Jsoup.connect(embedUrl).headers(headers).timeout(15000).get().html()
            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""")
            val urls = regex.findAll(html).map { it.value.trimEnd(',', ')', ';', '"', '\'') }.distinct().take(10).toList()

            urls.forEach { url ->
                callback(newExtractorLink("EmbedMaster", "EmbedMaster", url, null) {
                    this.referer = embedUrl; this.quality = 1080; this.headers = headers
                })
            }

            if (urls.isEmpty()) {
                callback(newExtractorLink("EmbedMaster", "EmbedMaster (Web)", embedUrl, null) {
                    this.referer = "https://embedmaster.link/"; this.quality = 0; this.headers = headers
                })
                log.append("Miss: Không tìm thấy link trực tiếp, trả về WebView.\n")
                copyToClipboard(log.toString())
            }
            return@withContext true
        } catch (e: Exception) {
            log.append("Error: ${e.message}\n")
            copyToClipboard(log.toString())
            return@withContext false
        }
    }

    private fun copyToClipboard(text: String) {
        val ctx = appContext ?: return
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("embedmaster_log", text))
                Toast.makeText(ctx, "Đã copy log lỗi", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
