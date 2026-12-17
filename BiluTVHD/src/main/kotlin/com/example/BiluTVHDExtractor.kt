package com.example

import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.app
import org.jsoup.Jsoup

// Extractor cho các server dạng /player/?url=...
class BiluPlayer : ExtractorApi() {
    override val name        = "BiluPlayer"
    override val mainUrl     = "https://bilutvhd.net"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val res  = app.get(url, referer = referer ?: mainUrl)
            val body = res.text

            // Tìm M3U8 đa chất lượng
            val qualities = listOf(
                "1080" to Qualities.P1080,
                "720"  to Qualities.P720,
                "480"  to Qualities.P480,
                "360"  to Qualities.P360
            )
            var found = false
            Regex("(https?://[^\"' ]+\\.m3u8[^\"' ]*)").findAll(body).forEach { m ->
                val q = qualities.firstOrNull { (k, _) -> m.value.contains(k) }
                callback(
                    ExtractorLink(
                        source  = name,
                        name    = "$name ${q?.first ?: ""}p",
                        url     = m.value,
                        referer = url,
                        quality = q?.second?.value ?: Qualities.Unknown.value,
                        isM3u8  = true
                    )
                )
                found = true
            }

            // Fallback MP4
            if (!found) {
                Regex("(https?://[^\"' ]+\\.mp4[^\"' ]*)").findAll(body).forEach { m ->
                    callback(
                        ExtractorLink(
                            source  = name,
                            name    = "$name MP4",
                            url     = m.value,
                            referer = url,
                            quality = Qualities.P720.value,
                            isM3u8  = false
                        )
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("BiluPlayer", "Extract error: ${e.message}")
        }
    }
}
