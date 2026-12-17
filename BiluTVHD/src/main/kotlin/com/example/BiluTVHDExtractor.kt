package com.example

import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities

// Đảm bảo import đúng đường dẫn của ExtractorApi trong phiên bản bạn dùng
// Nếu ExtractorApi() báo lỗi, hãy kiểm tra xem có cần constructor params không.
class BiluTVHDExtractor : ExtractorApi() {
    override val name: String = "BiluTVHD"
    override val mainUrl: String = "https://bilutvhd.com"
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // Sử dụng helper mới để tạo link tránh lỗi deprecated
        callback.invoke(
            ExtractorLink(
                source = this.name,
                name = this.name,
                url = url, // Thay bằng video url thực tế sau khi sniff
                referer = referer ?: "$mainUrl/",
                quality = Qualities.P1080.value,
                type = ExtractorLinkType.M3U8
            )
        )
    }
}
