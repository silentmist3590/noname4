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
    // KHAI BÁO COMPANION OBJECT Ở ĐÂY
    companion object {
        @Volatile var appContext: Context? = null
    }

    suspend fun invoke(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean = withContext(Dispatchers.IO) {
        try {
            val id = data.split(Regex("[^0-9]")).last { it.isNotBlank() }
            val embedUrl = "https://embedmaster.link/movie/$id?skin=onyx&autoplay=on"
            
            val doc = Jsoup.connect(embedUrl)
                .header("Referer", "https://embedmaster.link/")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36")
                .timeout(15000)
                .get()
            
            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)""")
            val urls = regex.findAll(doc.html()).map { it.value }.distinct().toList()

            for (url in urls) {
                callback(newExtractorLink("EmbedMaster", "EmbedMaster", url, null) {
                    referer = embedUrl
                    quality = 1080
                })
            }
            return@withContext urls.isNotEmpty()
        } catch (e: Exception) {
            // Log lỗi
            return@withContext false
        }
    }
}
