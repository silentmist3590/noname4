package com.lagradost

import java.net.URLEncoder

object NxshaConfig {
    // ===== ĐIỀN API KEY CỦA BẠN VÀO ĐÂY =====
    const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    const val OPENSUBTITLES_USER_AGENT = "Noname4-CloudStream/2.0"

    // ===== CẤU HÌNH DỰ PHÒNG PASSPHRASE (TÙY CHỌN) =====
    // Nếu site đổi khóa mã hóa (hoặc dùng khóa riêng cho _hash phản hồi khác với q),
    // thêm khóa vào danh sách này hoặc trỏ tới URL raw JSON {"passphrase":"..."} / text thuần do bạn tự host.
    const val REMOTE_PASSPHRASE_URL = ""
    val PASSPHRASE_FALLBACKS: List<String> = emptyList()
    val RESPONSE_PASSPHRASE_FALLBACKS: List<String> = emptyList()
    // ===== HẾT PHẦN ĐIỀN KEY =====

    const val SITE = "https://nxsha.space"
    const val TMDB_API = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    const val TMDB_KEY = "c3d997893bf55c01f39f821b53781547"
    const val TMDB_LANG = "vi-VN"

    const val WYZIE_API = "https://sub.wyzie.ru/search"
    const val OPENSUBS_API = "https://api.opensubtitles.com/api/v1"
    const val SUBDL_API = "https://api.subdl.com/api/v1/subtitles"
    const val SUBDL_DL = "https://dl.subdl.com"
    const val YTS_SUBS_BASE = "https://yts-subs.com"
    const val YIFY_SUBS_BASE = "https://yifysubtitles.ch"

    val SERVERS = listOf(
        "StreamFlix",
        "Mahalala - [Multi-Lang]",
        "Multi-bill-[Multi-Lang]",
        "CastVid",
        "Nitro - [Multi-Lang]",
        "AwsPly-[Multi-Lang]",
        "StremFx",
        "PureWave",
        "Vixo",
        "Stvvid",
        "Xuhd-[Multi-Lang]",
        "Zoko",
        "AnimeVid",
        "Hindi"
    )

    const val MAX_SERVERS = 30
    const val API_CONCURRENCY = 5
    const val SNIFF_TIMEOUT_MS = 15_000L
    const val SNIFF_GRACE_MS = 2_500L
    const val PROVIDER_TIMEOUT_MS = 20_000L
    const val MAX_SUBS_PER_LANG = 2
    const val MAX_WEB_SUBS = 4

    data class Target(val isTv: Boolean, val id: String, val season: Int?, val episode: Int?)

    // Chấp nhận cả "/movie/{id}" lẫn "movie:{id}", và "tv/{id}/{season}/{episode}"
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

    // Embed không có tham số server: trình phát tự chọn server
    fun plainEmbedUrl(id: String, isTv: Boolean, season: Int?, episode: Int?): String =
        if (isTv) "$SITE/embed/tv/$id/${season ?: 1}/${episode ?: 1}" else "$SITE/embed/movie/$id"

    fun embedUrl(id: String, isTv: Boolean, season: Int?, episode: Int?, server: String): String {
        val srv = URLEncoder.encode(server, "UTF-8").replace("+", "%20")
        return "${plainEmbedUrl(id, isTv, season, episode)}?server=$srv&one_server=true&autoplay=true&muted=true&disable_app_ad=true&disable_dl_button=true"
    }

    fun watchUrl(id: String, isTv: Boolean, season: Int?, episode: Int?): String =
        if (isTv) "$SITE/watch/tv/$id/${season ?: 1}/${episode ?: 1}" else "$SITE/watch/movie/$id"
}
