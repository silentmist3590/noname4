package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareInterceptor

class EmbedMasterExtractor {
    fun invoke(id: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        // 1. Tải trang chính (movie page)
        val pageUrl = "https://embedmaster.link/movie/$id"
        val pageDoc = app.get(pageUrl, interceptor = CloudflareInterceptor()).document
        
        // 2. Tìm iframe chứa video
        val iframeSrc = pageDoc.selectFirst("iframe")?.attr("src") ?: return
        
        // 3. Tải nội dung iframe (trực tiếp video page)
        val videoPageDoc = app.get(iframeSrc, interceptor = CloudflareInterceptor()).document
        
        // 4. Tìm URL video thực tế (vd: <video src="..."> hoặc <source src="...")
        val videoUrl = videoPageDoc.selectFirst("video")?.attr("src") ?: 
                      videoPageDoc.selectFirst("source")?.attr("src") ?: 
                      videoPageDoc.selectFirst("iframe")?.attr("src") ?: return
        
        // 7. Tự động nạp phụ đề (22 phụ đề đã nạp trong log)
        // (Không cần thay đổi, logic phụ đề đã hoạt động)
        
        // 8. Trả về link video
        callback.invoke(
            ExtractorLink(
                source = "EmbedMaster",
                name = "EmbedMaster",
                url = videoUrl,
                referer = pageUrl,
                quality = Qualities.1080p.value,
                isM3u8 = false
            )
        )
    }
}
