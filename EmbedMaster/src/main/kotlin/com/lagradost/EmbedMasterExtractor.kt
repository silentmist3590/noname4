@file:Suppress("DEPRECATION")

package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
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
            var id = when {
                data.startsWith("embedmaster:movie:") -> data.removePrefix("embedmaster:movie:")
                data.startsWith("embedmaster:tv:") -> data.removePrefix("embedmaster:tv:").substringBefore(":")
                else -> data
            }
            id = id.takeWhile { it.isLetterOrDigit() || it == '-' }
            if (id.isBlank()) {
                copyLogToClipboard("EmbedMaster: ID rỗng")
                return@withContext false
            }

            // Phụ đề (bọc try/catch: lỗi sub không làm hỏng video)
            try {
                EmbedMasterSubtitles.load(id, subtitleCallback)
            } catch (e: Exception) {
                log.append("Phụ đề lỗi (bỏ qua): ${e.message}\n")
            }

            // URL embed theo tài liệu của EmbedMaster
            val embedUrl = "$EMBED_BASE/movie/$id?skin=onyx&welcome_page=off&autoplay=on"
            val headers = mapOf(
                "Referer" to "$EMBED_BASE/",
                "Origin" to EMBED_BASE,
                "User-Agent" to UA
            )

            // Tải trang embed bằng Jsoup (tránh app.get không tồn tại)
            val doc: Document = Jsoup.connect(embedUrl)
                .headers(headers)
                .timeout(15000)
                .get()
            val html = doc.html()

            // Tìm link video trong HTML
            val mediaUrls = findMediaUrls(html)

            var delivered = 0
            for (url in mediaUrls) {
                callback(
                    ExtractorLink(
                        source = "EmbedMaster",
                        name = "EmbedMaster",
                        url = url,
                        referer = embedUrl,
                        quality = 1080,
                        isM3u8 = url.endsWith(".m3u8", ignoreCase = true),
                        headers = headers
                    )
                )
                delivered++
            }

            // Fallback: nếu không tìm thấy stream trực tiếp, trả URL iframe để Cloudstream mở WebView
            if (delivered == 0) {
                callback(
                    ExtractorLink(
                        source = "EmbedMaster",
                        name = "EmbedMaster (WebView)",
                        url = embedUrl,
                        referer = "$EMBED_BASE/",
                        quality = 0,
                        isM3u8 = false,
                        headers = headers
                    )
                )
                delivered = 1
            }

            log.append("Đã trả về $delivered luồng phát")
            copyLogToClipboard(log.toString())
            result = delivered > 0
        } catch (e: Exception) {
            log.append("Lỗi: ${e.javaClass.simpleName} - ${e.message}")
            copyLogToClipboard(log.toString())
            result = false
        }
        return@withContext result
    }

    private fun findMediaUrls(html: String): List<String> {
        val cleaned = html
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
        val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""")
        return regex.findAll(cleaned)
            .map { it.value.trimEnd(',', ')', ';', '"', '\'') }
            .filter { it.length > 12 }
            .distinct()
            .take(10)
            .toList()
    }

    private fun copyLogToClipboard(text: String) {
        val ctx = appContext ?: return
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("EmbedMaster Error Log", text))
                    Toast.makeText(ctx, "EmbedMaster: đã copy log lỗi", Toast.LENGTH_LONG).show()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }
}
