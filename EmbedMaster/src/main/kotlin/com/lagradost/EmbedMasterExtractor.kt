package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink // Import factory method
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

class EmbedMasterExtractor {
    companion object {
        @Volatile var appContext: Context? = null
        const val EMBED_BASE = "https://embedmaster.link"
    }

    suspend fun invoke(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean = withContext(Dispatchers.IO) {
        try {
            // ... (logics logic cũ giữ nguyên)
            val embedUrl = "$EMBED_BASE/movie/$data?skin=onyx&autoplay=on"
            val headers = mapOf("Referer" to "$EMBED_BASE/", "User-Agent" to "Mozilla/5.0...")
            
            val doc = Jsoup.connect(embedUrl).headers(headers).get()
            val mediaUrls = findMediaUrls(doc.html())

            for (url in mediaUrls) {
                // Dùng newExtractorLink thay vì constructor
                callback(newExtractorLink("EmbedMaster", "EmbedMaster", url, embedUrl, 1080, url.endsWith(".m3u8")))
            }
            return@withContext true
        } catch (e: Exception) { return@withContext false }
    }

    private fun findMediaUrls(html: String): List<String> {
        val regex = Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)""")
        return regex.findAll(html).map { it.value }.distinct().take(10).toList()
    }
}
