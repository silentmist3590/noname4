    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = app.get(url).document
            val title = doc.selectFirst("h1, .entry-title, .movie-title")?.text()?.trim() ?: return null
            
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".post-thumbnail img, .movie-poster img, .wp-post-image")?.absUrl("src")
                
            val description = doc.selectFirst("meta[name=description]")?.attr("content")
                ?: doc.selectFirst(".entry-content, .movie-description, .synopsis, .summary")?.text()?.trim()
                
            val year = Regex("""\b(19|20)\d{2}\b""").find(doc.text())?.value?.toIntOrNull()
            
            val isTv = url.contains("web-series", true) || url.contains("season", true) || 
                       doc.select(".entry-content a").count { it.text().contains(Regex("""(E\d+|Episode|Tập|Season)""", RegexOption.IGNORE_CASE)) } > 2

            if (isTv) {
                val eps = mutableListOf<Episode>()
                val seen = HashSet<String>()
                
                doc.select(".entry-content a, .download-links a, .server a").forEach { a ->
                    val epUrl = a.attr("abs:href")
                    val epName = a.text().trim().ifBlank { "Episode ${eps.size + 1}" }
                    if (epUrl.isNotBlank() && seen.add(epUrl) && (epUrl.contains("drive") || epUrl.contains("link") || epName.contains(Regex("""\d+""")))) {
                        eps.add(newEpisode(epUrl) {
                            this.name = epName
                            this.episode = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull() ?: (eps.size + 1)
                        })
                    }
                }
                
                if (eps.isEmpty()) eps.add(newEpisode(url) { this.name = "Episode 1"; this.episode = 1 })
                
                newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                    // Đã loại bỏ rating/score theo yêu cầu
                }
            } else {
                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                    // Đã loại bỏ rating/score theo yêu cầu
                }
            }
        } catch (e: Exception) {
            VegaLog.e("load", "Failed to load details for: $url", e)
            null
        }
    }
