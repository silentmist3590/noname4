override suspend fun loadLinks(
    data: String,
    isCasting: Boolean,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    ClipboardLogger.reset()
    ClipboardLogger.logAndCopy("=== PLAY ===", "data=$data")

    val isTv = data.contains("/tv/")
    val tmdbId = Regex("""/(movie|tv)/(\d+)""").find(data)?.groupValues?.get(2) ?: return false
    val season = if (isTv) Regex("""/tv/\d+/(\d+)/""").find(data)?.groupValues?.get(1)?.toIntOrNull() else null
    val episode = if (isTv) Regex("""/tv/\d+/\d+/(\d+)""").find(data)?.groupValues?.get(1)?.toIntOrNull() else null

    // ============================================
    // BƯỚC 1: LOAD VIDEO TRƯỚC (ưu tiên tuyệt đối)
    // ============================================
    var emitted = false
    try {
        val itemType = if (isTv) "tv" else "movie"
        val itemId = if (isTv && season != null && episode != null) "${tmdbId}_${season}_${episode}" else tmdbId
        val apiUrl = "$mainUrl/api/$itemType/$itemId"
        ClipboardLogger.logAndCopy("API", apiUrl)

        val json = app.get(apiUrl, headers = vrockHeaders()).text.let { JSONObject(it) }
        val serverNames = json.keys().asSequence().toList()

        for (key in serverNames) {
            val serverData = json.optJSONObject(key) ?: continue
            val rawUrl = serverData.optString("url", "")
            if (rawUrl.isBlank()) continue
            ClipboardLogger.logAndCopy("SERVER", "$key: ${rawUrl.take(40)}...")

            // Giải mã
            var candidateUrl: String? = tryDecrypt(rawUrl, AES_KEY_HEX_CURRENT, 12, 16)
            if (candidateUrl != null) {
                ClipboardLogger.logAndCopy("DECRYPT", "✓ Thanh cong (key hien tai)")
            } else {
                val attempts = listOf(
                    Triple(passphraseKey(), 16, 16), Triple(passphraseKey(), 12, 16),
                    Triple(sha256(PASS_PHRASE), 12, 16), Triple(sha256(PASS_PHRASE), 16, 16),
                    Triple(md5(PASS_PHRASE), 16, 16), Triple(md5(PASS_PHRASE), 12, 16)
                )
                for ((kb, ivL, tagL) in attempts) {
                    candidateUrl = tryDecrypt(rawUrl, kb, ivL, tagL)
                    if (candidateUrl != null) { ClipboardLogger.logAndCopy("DECRYPT", "✓ Legacy"); break }
                }
            }

            // Fallback pattern
            if (candidateUrl == null) {
                val patterns = listOf(
                    "$mainUrl/api/stream/$key/$rawUrl", "$mainUrl/api/stream/$rawUrl",
                    "https://cdn.vidrock.store/$key/$rawUrl", "https://cdn.vidrock.store/$rawUrl",
                    "https://cdn.vidrock.store/playlist/$rawUrl", "$mainUrl/stream/$rawUrl"
                )
                for (p in patterns) {
                    try {
                        val r = app.get(p, headers = vrockHeaders())
                        if (r.code in 200..299 && (r.text.contains("#EXTM3U") || r.text.contains(".m3u8"))) {
                            candidateUrl = p; break
                        }
                    } catch (_: Throwable) {}
                }
            }
            if (candidateUrl == null) continue

            ClipboardLogger.logAndCopy("CANDIDATE", "$key -> ${candidateUrl.take(100)}")

            when {
                candidateUrl.contains("cdn.vidrock.store/playlist/", true) || key == "Atlas" -> {
                    try {
                        val playlistResp = app.get(candidateUrl, headers = vrockHeaders()).text
                        val playlistArray = JSONArray(playlistResp)
                        for (i in 0 until playlistArray.length()) {
                            val stream = playlistArray.optJSONObject(i) ?: continue
                            val streamUrl = stream.optString("url", "")
                            if (streamUrl.isBlank()) continue
                            val quality = stream.optString("resolution", "?")
                            callback(newExtractorLink(name, "$name • $key (${quality}p)", streamUrl, ExtractorLinkType.VIDEO) {
                                this.referer = "$mainUrl/"; this.headers = streamHeaders()
                            })
                            emitted = true
                        }
                    } catch (_: Throwable) {}
                }
                candidateUrl.contains(".m3u8", true) -> {
                    try {
                        val links = M3u8Helper.generateM3u8(name, candidateUrl, "$mainUrl/", streamHeaders())
                        links.forEach { callback(it); emitted = true }
                        ClipboardLogger.logAndCopy("HLS", "✓ $key: ${links.size} qualities")
                    } catch (_: Throwable) {}
                }
                candidateUrl.contains(".mp4", true) -> {
                    callback(newExtractorLink(name, "$name • $key", candidateUrl, ExtractorLinkType.VIDEO) {
                        this.referer = "$mainUrl/"; this.headers = streamHeaders()
                    })
                    emitted = true
                }
            }
        }
    } catch (e: Exception) {
        ClipboardLogger.logAndCopy("API-ERR", "${e.message?.take(80)}")
    }

    if (!emitted) {
        ClipboardLogger.logAndCopy("LINKS", "❌ Không có stream nào")
        return false
    }

    // ============================================
    // BƯỚC 2: SUBTITLE SAU (fail-safe, không crash video)
    // ============================================
    try {
        var title: String? = null
        var year: Int? = null
        try {
            val type = if (isTv) "tv" else "movie"
            val meta = app.get("$tmdbApi/$type/$tmdbId?api_key=$tmdbKey", headers = tmdbHeaders()).parsedSafe<TmdbDetail>()
            title = meta?.title ?: meta?.name
            year = (meta?.releaseDate ?: meta?.firstAirDate)?.take(4)?.toIntOrNull()
        } catch (_: Throwable) {}

        withTimeoutOrNull(20_000L) {
            VrockSubtitleFetcher.fetchSubtitles(
                title = title, year = year, tmdbId = tmdbId,
                season = season, episode = episode,
                subtitleCallback = subtitleCallback
            )
        }
    } catch (e: Throwable) {
        ClipboardLogger.logAndCopy("SUBS-FAIL", "Subtitle loading failed (video vẫn OK): ${e.message?.take(80)}")
    }

    return true
}
