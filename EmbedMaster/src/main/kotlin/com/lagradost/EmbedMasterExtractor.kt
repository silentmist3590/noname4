package com.lagradost

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class EmbedMasterExtractor {
    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            var id = data.substringAfterLast(":")
            id = id.takeWhile { it.isLetterOrDigit() || it == '-' }
            if (id.isBlank()) {
                return@withContext false
            }

            // --- PHỤ ĐỀ (Stub, có thể bổ sung WyzieSub/OpenSubtitles sau) ---
            try {
                // Nếu bạn có class EmbedMasterSubtitles, hãy bỏ comment dòng sau:
                // EmbedMasterSubtitles.load(id, subtitleCallback)
            } catch (_: Exception) {
                // Bỏ qua lỗi phụ đề để không làm hỏng phát video
            }

            // --- LẤY LINK VIDEO THỰC TẾ TỪ IFRAME ---
            val embedUrl = "https://embedmaster.link/movie/$id?skin=onyx&welcome_page=off&autoplay=on"
            val headers = mapOf(
                "Referer" to "https://embedmaster.link/",
                "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
            )

            val doc: Document = Jsoup.connect(embedUrl)
                .headers(headers)
                .timeout(15000)
                .get()
            val html = doc.html()

            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""")
            val mediaUrls = regex.findAll(html)
                .map { it.value.trimEnd(',', ')', ';', '"', '\'') }
                .filter { it.length > 12 }
                .distinct()
                .take(10)
                .toList()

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

            return@withContext delivered > 0
        } catch (_: Exception) {
            return@withContext false
        }
    }
}
