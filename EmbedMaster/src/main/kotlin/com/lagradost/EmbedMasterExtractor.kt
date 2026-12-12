package com.lagradost

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

class EmbedMasterExtractor {
    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val id = data.substringAfterLast(":")
            val embedUrl = "https://embedmaster.link/movie/$id?skin=onyx&autoplay=on"
            
            val doc = Jsoup.connect(embedUrl).timeout(15000).get()
            val html = doc.html()
            
            // Tìm link .m3u8 hoặc .mp4
            val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)""")
            val mediaUrls = regex.findAll(html).map { it.value }.distinct()

            for (url in mediaUrls) {
                callback(
                    newExtractorLink("EmbedMaster", "EmbedMaster", url, ExtractorLinkType.VIDEO)
                )
            }
            return@withContext true
        } catch (e: Exception) {
            return@withContext false
        }
    }
}
