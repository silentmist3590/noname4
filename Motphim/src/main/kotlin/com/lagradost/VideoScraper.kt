package com.lagradost.motphimss

import android.content.Context
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLinkType

object VideoScraper {
    @Volatile
    var appContext: Context? = null

    data class VideoSource(
        val name: String,
        val url: String,
        val type: ExtractorLinkType,
        val quality: Int = 0,
        val referer: String = "https://motphimss.com/",
        val headers: Map<String, String> = emptyMap()
    )

    suspend fun extract(pageUrl: String): List<VideoSource> {
        val output = mutableListOf<VideoSource>()

        try {
            val html = app.get(
                url = pageUrl,
                headers = CloudflareHelper.headersOf("https://motphimss.com/")
            ).text

            val patterns = listOf(
                Regex("""https?://[^\s"'<>]+?\.m3u8(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE),
                Regex("""https?://[^\s"'<>]+?\.mp4(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE),
                Regex("""<source[^>]*src=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
                Regex("""file\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            )

            val urls = linkedSetOf<String>()

            for (pattern in patterns) {
                pattern.findAll(html).forEach { match ->
                    val raw = if (match.groupValues.size > 1) {
                        match.groupValues[1]
                    } else {
                        match.value
                    }

                    val clean = CloudflareHelper.cleanUrl(raw)
                    if (clean.startsWith("http")) {
                        urls.add(clean)
                    }
                }
            }

            urls.forEachIndexed { index, url ->
                val type = if (url.contains(".m3u8", true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }

                val quality = when {
                    url.contains("1080", true) -> 1080
                    url.contains("720", true) -> 720
                    url.contains("480", true) -> 480
                    else -> 0
                }

                output.add(
                    VideoSource(
                        name = "Motphimss Server ${index + 1}",
                        url = url,
                        type = type,
                        quality = quality,
                        referer = "https://motphimss.com/",
                        headers = CloudflareHelper.mediaHeaders("https://motphimss.com/")
                    )
                )
            }
        } catch (_: Throwable) {
        }

        return output.distinctBy { it.url }
    }
}
