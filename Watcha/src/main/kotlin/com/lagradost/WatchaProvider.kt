package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.toNewSearchResponseList
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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

    // ─────────────────────────────────────────────
    //  FETCH VỚI BYPASS CLOUDFLARE
    // ─────────────────────────────────────────────
    private suspend fun fetchWithCFBypass(url: String): Document? {
        val headers = CloudflareHelper.headersOf(mainUrl)

        return try {
            val response = app.get(url, headers = headers, timeout = 20)
            val html = response.text

            response.headers["set-cookie"]?.let { setCookie ->
                if (setCookie.contains("cf_clearance")) {
                    CloudflareHelper.saveCookies(
                        response.headers["cookie"] ?: setCookie
                    )
                }
            }

            if (CloudflareHelper.isBlockPage(html)) {
                return CloudflareHelper.webViewFetch(url, mainUrl)
            }

            org.jsoup.Jsoup.parse(html, url)
        } catch (e: Exception) {
            CloudflareHelper.webViewFetch(url, mainUrl)
        }
    }

    // ─────────────────────────────────────────────
    //  TRANG CHỦ
    // ─────────────────────────────────────────────
    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page == 1) {
            request.data
        } else {
            "${request.data.trimEnd('/')}/page/$page/"
        }

        val doc = fetchWithCFBypass(url)
            ?: return newHomePageResponse(request.name, emptyList())

        val items = parseMovieList(doc)

        return newHomePageResponse(
            request.name,
            items,
            hasNext = items.isNotEmpty()
        )
    }

    // ─────────────────────────────────────────────
    //  TÌM KIẾM (trả về SearchResponseList?)
    // ─────────────────────────────────────────────
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/search?keyword=$encoded&page=$page"

        val doc = fetchWithCFBypass(url) ?: return null
        val items = parseMovieList(doc)

        return items.toNewSearchResponseList(hasNext = items.isNotEmpty())
    }

    // ─────────────────────────────────────────────
    //  HÀM PARSE DANH SÁCH PHIM
    // ─────────────────────────────────────────────
    private fun parseMovieList(doc: Document): List<SearchResponse> {
        val selectors = listOf(
            "div.movie-item",
            "div.film",
            "article",
            "a[href*=/movie/]",
            "a[href*=/tv/]"
        )
        val elements = doc.select(selectors.joinToString(","))

        return elements.mapNotNull { element ->
            val anchor = element.selectFirst("a") ?: element
            val href = anchor.attr("href").takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            val title = anchor.attr("title").takeIf { it.isNotBlank() }
                ?: anchor.text().trim().takeIf { it.isNotBlank() }
                ?: anchor.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            val fullUrl = if (href.startsWith("http")) href else "$mainUrl$href"

            val poster = anchor.selectFirst("img")?.let { img ->
                img.attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
                    ?: img.attr("data-src").takeIf { it.isNotBlank() }
            }?.let { p -> if (p.startsWith("http")) p else "$mainUrl$p" }

            val type = if (fullUrl.contains("/tv/")) TvType.TvSeries else TvType.Movie

            newMovieSearchResponse(title, fullUrl, type) {
                this.posterUrl = poster
            }
        }.distinctBy { it.url }
    }
}
