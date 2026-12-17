package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

class BiluTVHDExtractor : ExtractorApi() {
    override var name = "BiluTVHD"
    override var mainUrl = "https://bilutvhd.net"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val fixedUrl = url.replace("/embed/", "/video/")

        // Link m3u8 trực tiếp
        if (fixedUrl.contains(".m3u8")) {
            callback(
                newExtractorLink(
                    source = name,
                    name   = name,
                    url    = fixedUrl,
                    type   = ExtractorLinkType.M3U8
                ) {
                    this.referer = referer ?: mainUrl
                    this.quality = Qualities.Unknown.value
                }
            )
            return
        }

        // Link mp4 trực tiếp
        if (fixedUrl.contains(".mp4")) {
            callback(
                newExtractorLink(
                    source = name,
                    name   = name,
                    url    = fixedUrl,
                    type   = ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer ?: mainUrl
                    this.quality = Qualities.Unknown.value
                }
            )
        }
    }
}
