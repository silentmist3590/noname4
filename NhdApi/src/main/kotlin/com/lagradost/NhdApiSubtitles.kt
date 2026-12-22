package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

/**
 * Bộ tải phụ đề theo đúng thứ tự của repo silentmist3590/noname4:
 * 1) Giữ phụ đề trực tiếp từ server/web (nếu có).
 * 2) Nguồn công cộng (Public) trước: Wyzie Sub -> OpenSub v3 (Stremio) -> OpenSub REST (trailers.to-UA).
 * 3) Nguồn API key riêng: Wyzie key -> OpenSubtitles v1 -> SubDL.
 * 4) Lấy NhdApiConfig.MAX_SUBS_VI phụ đề tiếng Việt; nếu không có thì fallback NhdApiConfig.MAX_SUBS_EN_FALLBACK phụ đề tiếng Anh.
 */
object NhdApiSubtitles {
    private val mapper = jacksonObjectMapper()
    private const val REST_OS_UA = "trailers.to-UA"

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SubCandidate(val lang: String, val label: String, val url: String, val source: String, val tier: String)

    suspend fun loadBestSubtitles(
        tmdbId: String?,
        imdbId: String?,
        season: Int?,
        episode: Int?,
        serverSubs: List<SubtitleFile>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val seen = HashSet<String>()
        serverSubs.forEach { s ->
            if (seen.add(s.url.lowercase())) subtitleCallback(s)
        }
        NhdApiLogger.stage("SUBTITLE", "Server subs: ${serverSubs.size}")

        val pool = ArrayList<SubCandidate>(24)

        // PUBLIC trước
        pool.addAll(fetchWyzie(tmdbId, imdbId, season, episode, "", "public"))
        pool.addAll(fetchOpenSubStremio(imdbId, season, episode))
        pool.addAll(fetchOpenSubRestLegacy(imdbId, season, episode))

        // API KEY riêng sau
        if (PluginPrefs.wyzieApiKey.isNotBlank()) {
            pool.addAll(fetchWyzie(tmdbId, imdbId, season, episode, PluginPrefs.wyzieApiKey, "apikey"))
        }
        if (PluginPrefs.openSubApiKey.isNotBlank()) {
            pool.addAll(fetchOpenSubOfficial(tmdbId, imdbId, season, episode, PluginPrefs.openSubApiKey, PluginPrefs.openSubBearerToken))
        }
        if (PluginPrefs.subdlApiKey.isNotBlank()) {
            pool.addAll(fetchSubDl(tmdbId, imdbId, season, episode, PluginPrefs.subdlApiKey))
        }

        val deduped = pool.filter { it.url.startsWith("http") && seen.add(it.url.lowercase()) }
        val viPicked = deduped.filter { it.lang == "vi" }
            .sortedBy { if (it.tier == "public") 0 else 1 }
            .take(NhdApiConfig.MAX_SUBS_VI)

        if (viPicked.isNotEmpty()) {
            viPicked.forEach { subtitleCallback(newSubtitleFile("Vietnamese - ${it.source} (${it.tier})", it.url)) }
            NhdApiLogger.stage("SUBTITLE", "Chọn ${viPicked.size} sub VI: ${viPicked.joinToString { it.source + ":" + it.tier }}")
            return
        }

        val enPicked = deduped.filter { it.lang == "en" }
            .sortedBy { if (it.tier == "public") 0 else 1 }
            .take(NhdApiConfig.MAX_SUBS_EN_FALLBACK)
        enPicked.forEach { subtitleCallback(newSubtitleFile("English - ${it.source} (${it.tier})", it.url)) }
        NhdApiLogger.stage("SUBTITLE", "Không có VI -> fallback ${enPicked.size} sub EN: ${enPicked.joinToString { it.source + ":" + it.tier }}")
    }

    private fun fetchWyzie(tmdbId: String?, imdbId: String?, season: Int?, episode: Int?, apiKey: String, tier: String): List<SubCandidate> = runCatching {
        val id = imdbId?.takeIf { it.startsWith("tt") } ?: tmdbId ?: return emptyList()
        val base = if (apiKey.isNotBlank()) NhdApiConfig.WYZIE_KEY_API else NhdApiConfig.WYZIE_PUBLIC_API
        val sb = StringBuilder("$base?id=${URLEncoder.encode(id, "UTF-8")}&language=vi,en&format=srt,vtt&limit=8")
        if (season != null && episode != null) sb.append("&season=$season&episode=$episode")
        if (apiKey.isNotBlank()) sb.append("&key=${URLEncoder.encode(apiKey, "UTF-8")}")
        val req = Request.Builder().url(sb.toString()).header("User-Agent", CloudflareHelper.defaultUserAgent).build()
        CloudflareHelper.safeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val root = mapper.readTree(resp.body?.string().orEmpty())
            val out = ArrayList<SubCandidate>()
            if (root.isArray) {
                for (item in root) {
                    val u = item.path("url").asText("")
                    val l = item.path("language").asText("").lowercase()
                    val lang = when { l.startsWith("vi") -> "vi"; l.startsWith("en") -> "en"; else -> "" }
                    if (u.isNotBlank() && lang.isNotBlank()) out.add(SubCandidate(lang, item.path("display").asText("Wyzie"), u, "Wyzie", tier))
                }
            }
            out
        }
    }.getOrDefault(emptyList())

    private fun fetchOpenSubStremio(imdbId: String?, season: Int?, episode: Int?): List<SubCandidate> = runCatching {
        val imdb = imdbId?.takeIf { it.startsWith("tt") } ?: return emptyList()
        val url = if (season != null && episode != null) {
            "${NhdApiConfig.OPENSUBS_STREMIO_PUBLIC}/series/$imdb:$season:$episode.json"
        } else {
            "${NhdApiConfig.OPENSUBS_STREMIO_PUBLIC}/movie/$imdb.json"
        }
        val req = Request.Builder().url(url).header("User-Agent", CloudflareHelper.defaultUserAgent).build()
        CloudflareHelper.safeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val subs = mapper.readTree(resp.body?.string().orEmpty()).path("subtitles")
            val out = ArrayList<SubCandidate>()
            if (subs.isArray) {
                for (node in subs) {
                    val c = node.path("lang").asText("").lowercase()
                    val lang = when { c == "vie" || c.startsWith("vi") -> "vi"; c == "eng" || c.startsWith("en") -> "en"; else -> "" }
                    val u = node.path("url").asText("")
                    if (lang.isNotBlank() && u.isNotBlank()) out.add(SubCandidate(lang, "OpenSub v3", u, "OpenSub", "public"))
                }
            }
            out
        }
    }.getOrDefault(emptyList())

    private fun fetchOpenSubRestLegacy(imdbId: String?, season: Int?, episode: Int?): List<SubCandidate> = runCatching {
        val numId = imdbId?.removePrefix("tt")?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() } ?: return emptyList()
        val seg = buildString {
            if (episode != null) append("/episode-$episode")
            append("/imdbid-$numId")
            if (season != null) append("/season-$season")
        }
        val out = ArrayList<SubCandidate>()
        for ((iso3, iso2) in listOf("vie" to "vi", "eng" to "en")) {
            val url = "${NhdApiConfig.OPENSUBS_REST_LEGACY}$seg/sublanguageid-$iso3"
            val req = Request.Builder().url(url).header("User-Agent", REST_OS_UA).build()
            CloudflareHelper.safeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val arr = mapper.readTree(resp.body?.string().orEmpty())
                if (arr.isArray) {
                    arr.take(2).forEach { node ->
                        val dl = node.path("SubDownloadLink").asText("").replace(".gz", "")
                        if (dl.startsWith("http")) out.add(SubCandidate(iso2, "OpenSub REST", dl, "OpenSubRest", "public"))
                    }
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    private fun fetchOpenSubOfficial(tmdbId: String?, imdbId: String?, season: Int?, episode: Int?, apiKey: String, bearer: String): List<SubCandidate> = runCatching {
        val sb = StringBuilder("${NhdApiConfig.OPENSUBS_API}?languages=vi,en")
        when {
            !imdbId.isNullOrBlank() -> sb.append("&imdb_id=${imdbId.removePrefix("tt")}")
            !tmdbId.isNullOrBlank() -> sb.append("&tmdb_id=$tmdbId")
            else -> return emptyList()
        }
        if (season != null && episode != null) sb.append("&season_number=$season&episode_number=$episode")
        val rb = Request.Builder().url(sb.toString())
            .header("Api-Key", apiKey)
            .header("User-Agent", NhdApiConfig.OPENSUBTITLES_USER_AGENT)
            .header("Accept", "application/json")
        if (bearer.isNotBlank()) rb.header("Authorization", "Bearer $bearer")
        CloudflareHelper.safeClient.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val data = mapper.readTree(resp.body?.string().orEmpty()).path("data")
            val out = ArrayList<SubCandidate>()
            if (data.isArray) {
                for (item in data.take(8)) {
                    val attr = item.path("attributes")
                    val c = attr.path("language").asText("").lowercase()
                    val lang = when { c.startsWith("vi") -> "vi"; c.startsWith("en") -> "en"; else -> "" }
                    val fileId = attr.path("files").firstOrNull()?.path("file_id")?.asLong(0L) ?: 0L
                    if (lang.isNotBlank() && fileId > 0L) {
                        resolveOpenSubDownloadUrl(fileId, apiKey, bearer)?.let { dl ->
                            out.add(SubCandidate(lang, attr.path("release").asText("OpenSub v1"), dl, "OpenSub", "apikey"))
                        }
                    }
                }
            }
            out
        }
    }.getOrDefault(emptyList())

    private fun resolveOpenSubDownloadUrl(fileId: Long, apiKey: String, bearer: String): String? = runCatching {
        val body = """{"file_id":$fileId,"sub_format":"srt"}""".toRequestBody("application/json; charset=utf-8".toMediaType())
        val rb = Request.Builder().url(NhdApiConfig.OPENSUBS_DL_API).post(body)
            .header("Api-Key", apiKey)
            .header("User-Agent", NhdApiConfig.OPENSUBTITLES_USER_AGENT)
        if (bearer.isNotBlank()) rb.header("Authorization", "Bearer $bearer")
        CloudflareHelper.safeClient.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            mapper.readTree(resp.body?.string().orEmpty()).path("link").asText("").takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    private fun fetchSubDl(tmdbId: String?, imdbId: String?, season: Int?, episode: Int?, apiKey: String): List<SubCandidate> = runCatching {
        val sb = StringBuilder("${NhdApiConfig.SUBDL_API}?api_key=${URLEncoder.encode(apiKey, "UTF-8")}&languages=VI,EN&subs_per_page=10")
        when {
            !tmdbId.isNullOrBlank() -> sb.append("&tmdb_id=$tmdbId")
            !imdbId.isNullOrBlank() -> sb.append("&imdb_id=$imdbId")
            else -> return emptyList()
        }
        if (season != null && episode != null) sb.append("&type=tv&season_number=$season&episode_number=$episode")
        else sb.append("&type=movie")
        val req = Request.Builder().url(sb.toString()).header("User-Agent", CloudflareHelper.defaultUserAgent).build()
        CloudflareHelper.safeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val subs = mapper.readTree(resp.body?.string().orEmpty()).path("subtitles")
            val out = ArrayList<SubCandidate>()
            if (subs.isArray) {
                for (item in subs) {
                    val rawPath = item.path("url").asText("")
                    val fullUrl = if (rawPath.startsWith("http")) rawPath else "${NhdApiConfig.SUBDL_DL}$rawPath"
                    val c = item.path("lang").asText("").lowercase()
                    val lang = when { c.contains("viet") || c.startsWith("vi") -> "vi"; c.contains("eng") || c.startsWith("en") -> "en"; else -> "" }
                    if (lang.isNotBlank() && fullUrl.startsWith("http")) {
                        out.add(SubCandidate(lang, item.path("release_name").asText("SubDL"), fullUrl, "SubDL", "apikey"))
                    }
                }
            }
            out
        }
    }.getOrDefault(emptyList())
}
