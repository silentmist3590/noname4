// Thay thế file WatchaProvider.kt
// Lưu ý: Đã loại bỏ logic clipboard log để bảo mật.
// Sử dụng CloudflareHelper.getCookies() chuẩn.

package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import java.net.URLEncoder

class WatchaProvider : MainAPI() {
    override var mainUrl = "https://www.watcha.fun"
    override var name = "Watcha"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Trending",
        "$mainUrl/movies" to "Movies",
        "$mainUrl/tv-shows" to "TV Shows"
    )

    private suspend fun fetchWithCFBypass(url: String): Document? {
        val cookies = CloudflareHelper.getCookies()
        val headers = CloudflareHelper.headersOf(mainUrl) // Đã bao gồm cookie nếu có
        
        val response = app.get(url, headers = headers, timeout = 20)
        val html = response.text
        
        if (CloudflareHelper.isBlockPage(html)) {
            return CloudflareHelper.webViewFetch(url, mainUrl)
        }
        return org.jsoup.Jsoup.parse(html, url)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
        val doc = fetchWithCFBypass(url) ?: return newHomePageResponse(request.name, emptyList())
        val items = parseList(doc)
        // Cloudstream 4.5.2 dùng hasNext để tự gợi ý load trang tiếp theo
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    // ... (Giữ nguyên parseList và search, load)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetchWithCFBypass(data) ?: return false
        
        // 1. Phụ đề có sẵn trên trang (Đáng tin cậy nhất)
        doc.select("track[kind=subtitles], track[kind=captions]").forEach { track ->
            val src = track.attr("abs:src")
            val label = track.attr("label").ifBlank { track.attr("srclang") }
            if (src.isNotBlank()) subtitleCallback(SubtitleFile(label, src))
        }

        // 2. Load video links (Tối ưu hóa)
        doc.select("a[data-iframe]").forEach { a ->
            val href = a.attr("abs:data-iframe")
            loadExtractor(href, mainUrl, subtitleCallback, callback)
        }
        
        return true
    }
}
