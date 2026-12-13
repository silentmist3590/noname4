package com.lagradost

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

class EmbedMasterExtractor {
    companion object {
        @Volatile var appContext: android.content.Context? = null
    }

    suspend fun invoke(
        data: String, 
        subtitleCallback: (SubtitleFile) -> Unit, 
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            // data đã được Provider làm sạch, chỉ còn ID: "1765072"
            val id = data.filter { it.isDigit() }
            if (id.isEmpty()) return@withContext false
            
            val embedUrl = "https://embedmaster.link/movie/$id?skin=onyx&autoplay=on"
            
            val doc = Jsoup.connect(embedUrl)
                .header("Referer", "https://embedmaster.link/")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/110.0.0.0 Safari/537.36")
                .timeout(15000)
                .ignoreHttpErrors(true)
                .get()
            
            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""")
            val urls = regex.findAll(doc.html()).map { it.value }.distinct().toList()

            for (url in urls) {
                callback(newExtractorLink("EmbedMaster", "EmbedMaster", url, null) {
                    this.referer = embedUrl
                    this.quality = 1080
                })
            }
            
            if (urls.isEmpty()) {
                callback(newExtractorLink("EmbedMaster", "EmbedMaster (WebView)", embedUrl, null) {
                    this.referer = "https://embedmaster.link/"
                })
            }
            
            return@withContext true
        } catch (e: Exception) {
            return@withContext false
        }
    }
}
