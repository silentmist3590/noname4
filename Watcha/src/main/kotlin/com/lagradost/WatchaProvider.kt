package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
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

            // Lưu cookie nếu response có set-cookie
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
            // Fallback: thử WebView
            CloudflareHelper.webViewFetch(url, mainUrl)
        }
    }

    // ─────────────────────────────────────────────
    //  TRANG CHỦ - PHÂN TRANG TỰ ĐỘNG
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
            ?: return newErrorHomePageResponse(request.name)

        val items = parseMovieList(doc)

        // Tự load thêm trang nếu có nội dung
        return newHomePageResponse(
            request.name,
            items,
            hasNext = items.isNotEmpty()
        )
    }

    // ─────────────────────────────────────────────
    //  TÌM KIẾM
    // ─────────────────────────────────────────────

    override suspend fun search(query: String, page: Int): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/search?keyword=$encoded&page=$page"

        val doc = fetchWithCFBypass(url) ?: return emptyList()
