package com.lagradost

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink

class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = true   // ← ĐỔI TỪ false SANG true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        // Trả về danh sách rỗng nhưng đủ để Cloudstream hiển thị plugin trên màn hình chính
        return newHomePageResponse(emptyList(), false)
    }

    override suspend fun search(query: String): List<com.lagradost.cloudstream3.SearchResponse>? {
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        var id = url
        if (id.contains("embedmaster:movie:")) {
            id = id.removePrefix("embedmaster:movie:")
        } else if (id.contains("/movie/")) {
            id = id.substringAfterLast("/movie/").substringBefore("/")
        }
        id = id.takeWhile { it.isLetterOrDigit() || it == '-' }
        if (id.isBlank()) id = "unknown"

        return newMovieLoadResponse(
            "EmbedMaster",
            url,
            TvType.Movie,
            "embedmaster:movie:$id"
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return EmbedMasterExtractor().invoke(data, subtitleCallback, callback)
    }
}
