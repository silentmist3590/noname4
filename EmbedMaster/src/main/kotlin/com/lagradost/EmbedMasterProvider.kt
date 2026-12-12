package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup

class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // --- GIỮ NGUYÊN PHẦN CATALOG CỦA FILE GỐC ---
    override val mainPage = mainPageOf(
        "/trending/movie/week" to "Trending Movies",
        "/trending/tv/week" to "Trending TV Shows",
        "/movie/now_playing" to "Now Playing",
        "/movie/popular" to "Popular Movies"
    )

    override suspend fun load(url: String): LoadResponse? {
        // Log lỗi cũ của bạn cho thấy dataUrl có dạng "embedmaster:..."
        var id = url
        if (id.contains("embedmaster:movie:")) {
            id = id.removePrefix("embedmaster:movie:")
        } else if (id.contains("/movie/")) {
            id = id.substringAfterLast("/movie/").substringBefore("/")
        }
        id = id.takeWhile { it.isLetterOrDigit() || it == '-' }

        return newMovieLoadResponse("EmbedMaster", url, TvType.Movie, "embedmaster:movie:$id")
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Dùng extractor sniff video mới
        return EmbedMasterExtractor().invoke(data, subtitleCallback, callback)
    }
    
    // XÓA HÀM getMainPage (để dự án dùng mainPageOf gốc)
}
