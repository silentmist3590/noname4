package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink

class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return newHomePageResponse(emptyList(), false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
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

        return newMovieLoadResponse(name = "EmbedMaster",
            url = url,
            apiName = this.name,
            type = TvType.Movie,
            dataUrl = "embedmaster:movie:$id") {
            // initializer (nếu cần set thêm thuộc tính sau)
        }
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
