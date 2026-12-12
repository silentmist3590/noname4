package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareInterceptor

class EmbedMasterProvider : MainAPI() {
    override var mainUrl = "https://embedmaster.link"
    override var name = "EmbedMaster"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val lang = "vi"

    override fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/movies?page=$page"
        val doc = app.get(url, interceptor = CloudflareInterceptor()).document
        
        // Sửa: Lấy ID từ path (vd: /movie/969681 → 969681)
        val items = doc.select(".movie-card").mapNotNull { 
            val href = it.selectFirst("a")?.attr("href")
            if (href?.contains("movie/") == true) {
                val id = href.split('/').lastOrNull() // "969681"
                if (id != null) {
                    val title = it.selectFirst(".title")?.text() ?: return@mapNotNull null
                    val poster = it.selectFirst("img")?.attr("data-src")
                    MovieSearchResponse(title, href, this.name, TvType.Movie, poster, id)
                }
            }
        }
        return HomePageResponse(arrayListOf(HomePageList("Mới nhất", items)))
    }

    override fun load(url: String): LoadResponse {
        // Sửa: Lấy ID từ path (vd: /movie/969681 → 969681)
        val id = url.split('/').lastOrNull() ?: "tt000000"
        val doc = app.get(url, interceptor = CloudflareInterceptor()).document
        val title = doc.selectFirst("h1.title")?.text() ?: "Unknown Title"
        
        return MovieLoadResponse(title, url, this.name, TvType.Movie, id)
    }

    override fun loadLinks(
        data: String, 
        isCasting: Boolean, 
        subtitleCallback: (SubtitleFile) -> Unit, 
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data = "969681" (ID từ path)
        EmbedMasterExtractor().invoke(id, subtitleCallback, callback)
        return true
    }
}
