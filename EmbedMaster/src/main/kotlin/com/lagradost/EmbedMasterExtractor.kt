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
            // SỬA LỖI TÁCH ID: Xóa tất cả các đường dẫn dư thừa, chỉ lấy số ID cuối
            val id = data.split('/').last().filter { it.isDigit() }
            
            if (id.isBlank()) {
                log.append("Error: ID không hợp lệ\n")
                copyToClipboard(log.toString())
                return@withContext false
            }

            val embedUrl = "$EMBED_BASE/movie/$id?skin=onyx&autoplay=on"
            log.append("Embed URL: $embedUrl\n")
            
            val headers = mapOf("Referer" to "https://embedmaster.link/", "User-Agent" to UA)

            val doc = Jsoup.connect(embedUrl).headers(headers).timeout(15000).get()
            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)""")
            val urls = regex.findAll(doc.html()).map { it.value }.distinct().toList()

            for (url in urls) {
                callback(
                    newExtractorLink("EmbedMaster", "EmbedMaster", url, null) {
                        referer = embedUrl
                        quality = 1080
                        this.headers = headers
                    }
                )
            }
            
            return@withContext urls.isNotEmpty()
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
