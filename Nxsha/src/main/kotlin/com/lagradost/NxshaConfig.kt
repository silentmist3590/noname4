package com.lagradost

import java.net.URLEncoder

object NxshaConfig {
    // ===== ĐIỀN API KEY CỦA BẠN VÀO ĐÂY =====
    const val OPENSUBTITLES_API_KEY = "YOUR_OPENSUBTITLES_API_KEY"
    const val SUBDL_API_KEY = "YOUR_SUBDL_API_KEY"
    // OpenSubtitles yêu cầu User-Agent riêng cho ứng dụng của bạn
    const val OPENSUBTITLES_USER_AGENT = "Noname4-CloudStream/2.0"
    // ===== HẾT PHẦN ĐIỀN KEY =====

    const val SITE = "https://nxsha.space"
    const val TMDB_API = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    const val TMDB_KEY = "c3d997893bf55c01f39f821b53781547"
    const val TMDB_LANG = "vi-VN"

    const val WYZIE_API = "https://sub.wyzie.ru/search"
    const val OPENSUBS_API = "https://api.opensubtitles.com/api/v1"
    const val SUBDL_API = "https://api.subdl.com/api/v1/subtitles"
    const val SUBDL_DL = "https://dl.subdl.com"

    // Danh sách server lấy từ trang /embed. Sniff tuần tự theo thứ tự này.
    val SERVERS = listOf(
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

    // Số server tối đa sniff mỗi lần. Mỗi server mở một WebView nên giới hạn để tiết kiệm RAM 1GB.
    const val MAX_SERVERS = 5
    const val SNIFF_TIMEOUT_MS = 20_000L
    const val SNIFF_GRACE_MS = 2_500L
    const val PROVIDER_TIMEOUT_MS = 10_000L
    const val MAX_SUBS_PER_LANG = 2
    const val MAX_WEB_SUBS = 4

    fun embedUrl(id: String, isTv: Boolean, season: Int?, episode: Int?, server: String): String {
        val path = if (isTv) "$SITE/embed/tv/$id/${season ?: 1}/${episode ?: 1}" else "$SITE/embed/movie/$id"
        val srv = URLEncoder.encode(server, "UTF-8").replace("+", "%20")
        return "$path?server=$srv&one_server=true&autoplay=true&muted=true&disable_app_ad=true&disable_dl_button=true"
    }
}
