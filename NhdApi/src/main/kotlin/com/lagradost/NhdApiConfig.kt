package com.lagradost

import java.net.URLEncoder

/**
 * Cấu hình trung tâm theo đúng cấu trúc NxshaConfig.kt của repo silentmist3590/noname4.
 * Có thể điền trực tiếp API key ở đây HOẶC nhập trong hộp thoại Cài đặt plugin trên Android TV.
 */
object NhdApiConfig {
    // ===== ĐIỀN API KEY CỦA BẠN VÀO ĐÂY (HOẶC TRONG SETTINGS TRÊN TV) =====
    const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    const val OPENSUBTITLES_BEARER_TOKEN = ""
    const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    const val WYZIE_API_KEY = "wyzie-nqcqvfbyn1usfhn97uzkidw4rzqmvxwh"
    const val OPENSUBTITLES_USER_AGENT = "Noname4-CloudStream/2.0"

 // ===== CẤU HÌNH DỰ PHÒNG PASSPHRASE (TÙY CHỌN) =====
    // Trỏ tới URL raw JSON {"passphrase":"..."} hoặc text thuần nếu web đổi khóa mã hóa
    const val REMOTE_PASSPHRASE_URL = ""
    val PASSPHRASE_FALLBACKS: List<String> = listOf("nhdapi", "nhdplay")
    val RESPONSE_PASSPHRASE_FALLBACKS: List<String> = emptyList()
 
    // ===== NGUỒN PHIM & TMDB =====
    const val SITE = "https://nhdapi.com"
    const val NHD_SUBSCRIBER_KEY = ""
    const val TMDB_API = "https://api.themoviedb.org/3"
    const val TMDB_KEY = "c3d997893bf55c01f39f821b53781547"
    const val TMDB_READ_TOKEN = ""
    const val TMDB_LANG = "vi-VN"
 
    // ===== PHỤ ĐỀ =====
    const val WYZIE_PUBLIC_API = "https://sub.wyzie.ru/search"
    const val WYZIE_KEY_API = "https://sub.wyzie.io/search"
    const val OPENSUBS_STREMIO_PUBLIC = "https://opensubtitles-v3.strem.io/subtitles"
    const val OPENSUBS_REST_LEGACY = "https://rest.opensubtitles.org/search"
    const val OPENSUBS_API = "https://api.opensubtitles.com/api/v1/subtitles"
    const val OPENSUBS_DL_API = "https://api.opensubtitles.com/api/v1/download"
    const val SUBDL_API = "https://api.subdl.com/api/v1/subtitles"
    const val SUBDL_DL = "https://dl.subdl.com"
 
    // ===== GIỚI HẠN CHO ANDROID TV 7 (1GB RAM) =====
    const val API_CONCURRENCY = 3
    const val SNIFF_TIMEOUT_MS = 18000L
    const val SERVER_LOAD_TIMEOUT_MS = 30_000L
    const val HTTP_TIMEOUT_SEC = 15L
    const val MAX_SUBS_VI = 2
    const val MAX_SUBS_EN_FALLBACK = 2
    const val MAX_LOG_LINES = 120
    const val LOCAL_PROXY_PORT = 18989
 
    data class Target(val isTv: Boolean, val id: String, val season: Int?, val episode: Int?)
 
    // Chấp nhận cả "/movie/{id}", "movie:{id}", "nhdapi://movie/{id}", và "tv/{id}/{season}/{episode}"
    private val TARGET_RE = Regex("""(movie|tv)[/:](\d+)(?:[/:](\d+)[/:](\d+))?""")
 
    fun parseTarget(data: String): Target? {
        val m = TARGET_RE.find(data) ?: return null
        return Target(
            isTv = m.groupValues[1] == "tv",
            id = m.groupValues[2],
            season = m.groupValues[3].toIntOrNull(),
            episode = m.groupValues[4].toIntOrNull()
        )
    }
 
    fun embedUrl(id: String, isTv: Boolean, season: Int?, episode: Int?, subKey: String = PluginPrefs.nhdSubscriberKey): String {
        val base = PluginPrefs.baseUrl
        val keyParam = subKey.takeIf { it.isNotBlank() }?.let { "&key=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        return if (isTv) {
            "$base/tv/$id/${season ?: 1}/${episode ?: 1}?autoplay=0$keyParam"
        } else {
            "$base/movie/$id?autoplay=0$keyParam"
        }
    }
 
    fun queryFallbackUrl(id: String, isTv: Boolean, season: Int?, episode: Int?, subKey: String = PluginPrefs.nhdSubscriberKey): String {
        val base = PluginPrefs.baseUrl
        val keyParam = subKey.takeIf { it.isNotBlank() }?.let { "&key=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        return if (isTv) {
            "$base/tv?id=$id&season=${season ?: 1}&episode=${episode ?: 1}$keyParam"
        } else {
            "$base/movie?id=$id$keyParam"
        }
    }
 
    fun streamApiUrl(id: String, isTv: Boolean, season: Int?, episode: Int?): String {
        val base = PluginPrefs.baseUrl
        return if (isTv) {
            "$base/stream/tv?id=$id&season=${season ?: 1}&episode=${episode ?: 1}"
        } else {
            "$base/stream/movie?id=$id"
        }
    }
 
    fun playerRefererUrl(id: String, isTv: Boolean, season: Int?, episode: Int?): String {
        val base = PluginPrefs.baseUrl
        return if (isTv) {
            "$base/player/tv/$id/${season ?: 1}/${episode ?: 1}"
        } else {
            "$base/player/movie/$id"
        }
    }
 
    // Endpoint phụ đề chính thức từ tài liệu https://nhdapi.com/#api
    fun subtitlesApiUrl(id: String, isTv: Boolean, season: Int?, episode: Int?): String {
        val base = PluginPrefs.baseUrl
        return if (isTv) {
            "$base/stream/subtitles/tv/$id/${season ?: 1}/${episode ?: 1}"
        } else {
            "$base/stream/subtitles/movie/$id"
        }
    }
}
 
