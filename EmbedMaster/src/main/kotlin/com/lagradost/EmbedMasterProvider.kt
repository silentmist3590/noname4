@file:Suppress("DEPRECATION")

package com.lagradost

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink

class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override var lang = "vi"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return HomePageResponse(emptyList(), false)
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

        return MovieLoadResponse(
            name = "EmbedMaster",
            url = url,
            apiName = this.name,
            type = TvType.Movie,
            dataUrl = "embedmaster:movie:$id",
            posterUrl = null,
            year = null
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

@file:Suppress("DEPRECATION") // Tắt warning deprecated nếu Android Studio vẫn còn báo
