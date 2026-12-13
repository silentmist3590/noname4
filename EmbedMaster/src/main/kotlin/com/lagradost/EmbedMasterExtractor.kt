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
        const val EMBED_BASE = "https://embedmaster.link"
        const val UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val log = StringBuilder("EmbedMaster Log: $data\n")
        try {
            // SỬA LỖI TÁCH ID TRIỆT ĐỂ: Lấy chuỗi số cuối cùng xuất hiện trong data
            val id = data.split(Regex("[^0-9]")).last { it.isNotBlank() }
            
            val embedUrl = "$EMBED_BASE/movie/$id?skin=onyx&autoplay=on"
            log.append("Cleaned ID: $id | Final Embed URL: $embedUrl\n")
            
            val headers = mapOf("Referer" to "https://embedmaster.link/", "User-Agent" to UA)

            val doc = Jsoup.connect(embedUrl).headers(headers).timeout(15000).get()
            val html = doc.html()
            
            // Regex bắt link media
            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)""")
            val urls = regex.findAll(html).map { it.value }.distinct().toList()

            for (url in urls) {
                callback(
                    newExtractorLink("EmbedMaster", "EmbedMaster", url, null) {
                        referer = embedUrl
                        quality = 1080
                        this.headers = headers
                    }
                )
            }
            
            if (urls.isEmpty()) {
                log.append("Không tìm thấy stream, trả fallback WebView.\n")
                callback(
                    newExtractorLink("EmbedMaster", "EmbedMaster (WebView)", embedUrl, null) {
                        referer = "https://embedmaster.link/"
                        quality = 0
                        this.headers = headers
                    }
                )
                return@withContext true // Vẫn trả true để Cloudstream hiển thị WebView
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
