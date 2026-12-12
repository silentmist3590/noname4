package com.lagradost

import com.lagradost.cloudstream3.SubtitleFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.net.URLEncoder

object EmbedMasterSubtitles {
    private const val UA = "EmbedMasterCloudstream v1.0"

    suspend fun load(id: String, subtitleCallback: (SubtitleFile) -> Unit) = withContext(Dispatchers.IO) {
        if (id.startsWith("tt")) {
            try {
                val url = "https://sub.wyzie.ru/search?imdb_id=${URLEncoder.encode(id.removePrefix("tt"), "UTF-8")}"
                Jsoup.connect(url).userAgent(UA).get()
                // Parse JSON/HTML tại đây tùy cấu trúc thật của WyzieSub
                // Ví dụ: subtitleCallback(SubtitleFile("Tiếng Việt", "https://.../sub.vtt", "vi"))
            } catch (_: Exception) {}
        }

        // OpenSubtitles cần API key riêng. Nếu bạn có key, hãy bổ sung ở đây.
        // Mục tiêu: tối đa 2 sub Việt; nếu không có sub Việt thì lấy tối đa 2 sub Anh.
    }
}
