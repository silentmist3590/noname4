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
import org.jsoup.nodes.Document

class EmbedMasterExtractor {
    companion object {
        @Volatile var appContext: Context? = null
        const val EMBED_BASE = "https://embedmaster.link"
        const val UA = "Mozilla/5.0 (Linux; Android 7.0; SM-T500) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108.0.0.0 Safari/537.36"
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val log = StringBuilder("EmbedMaster loadLinks: $data\n")
        var result = false
        try {
            var id = data.substringAfterLast(":")
            id = id.takeWhile { it.isLetterOrDigit() || it == '-' }
            
            // 1. Phụ đề (Giữ nguyên logic của file gốc của bạn)
            try {
                // Giả sử EmbedMasterSubtitles đã có sẵn
                EmbedMasterSubtitles.load(id, subtitleCallback)
            } catch (e: Exception) {
                log.append("Phụ đề lỗi: ${e.message}\n")
            }

            // 2. Sniff video thực tế (Kết hợp logic của tôi)
            val embedUrl = "$EMBED_BASE/movie/$id?skin=onyx&welcome_page=off&autoplay=on"
            val headers = mapOf(
                "Referer" to "$EMBED_BASE/",
                "User-Agent" to UA
            )

            // Tải trang embed bằng Jsoup
            val doc: Document = Jsoup.connect(embedUrl)
                .headers(headers)
                .timeout(15000)
                .get()
            val html = doc.html()

            // Regex trích xuất link video thật (.m3u8, .mp4)
            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""")
            val mediaUrls = regex.findAll(html).map { it.value.trimEnd(',', ')', ';', '"', '\'') }.distinct().take(10).toList()

            var delivered = 0
            for (url in mediaUrls) {
                callback(
                    newExtractorLink("EmbedMaster", "EmbedMaster", url, null) {
                        referer = embedUrl
                        quality = 1080
                        this.headers = headers
                    }
                )
                delivered++
            }

            // Fallback (giữ nguyên để tránh trường hợp sniff trắng tay)
            if (delivered == 0) {
                callback(
                    newExtractorLink("EmbedMaster", "EmbedMaster (WebView)", embedUrl, null) {
                        referer = "https://embedmaster.link/"
                        quality = 0
                        this.headers = headers
                    }
                )
                delivered = 1
            }

            result = delivered > 0
        } catch (e: Exception) {
            log.append("Lỗi: ${e.message}")
            result = false
        }
        return@withContext result
    }
}
