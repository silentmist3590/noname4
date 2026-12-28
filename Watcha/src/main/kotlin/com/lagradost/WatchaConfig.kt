package com.lagradost

object WatchaConfig {
    const val SITE = "https://www.watcha.fun"
    const val TMDB_API = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    const val TMDB_KEY = "c3d997893bf55c01f39f821b53781547"
    const val TMDB_LANG = "en-US"
    const val TMDB_IMG_W500 = "https://image.tmdb.org/t/p/w500"
    const val TMDB_IMG_W1280 = "https://image.tmdb.org/t/p/w1280"

    const val SNIFF_TIMEOUT_MS = 18_000L
    const val SNIFF_GRACE_MS = 2_500L
    const val MAX_LINKS = 4
    const val MAX_SUBS_PER_LANG = 2
    const val MAX_WEB_SUBS = 4

    data class Target(
        val isTv: Boolean,
        val id: String,
        val season: Int? = null,
        val episode: Int? = null
    )

    private val TARGET_RE = Regex("""(?:watch/)?(movie|tv)[/:](\d+)(?:[/:](\d+)[/:](\d+))?""")

    fun parseTarget(data: String): Target? {
        val m = TARGET_RE.find(data) ?: return null
        return Target(
            isTv = m.groupValues[1] == "tv",
            id = m.groupValues[2],
            season = m.groupValues[3].toIntOrNull(),
            episode = m.groupValues[4].toIntOrNull()
        )
    }

    /** Các đường dẫn xem phim ứng viên trên watcha.fun theo chuẩn TMDB */
    fun candidatePages(t: Target): List<String> {
        return if (t.isTv) {
            val s = t.season ?: 1
            val e = t.episode ?: 1
            listOf(
                "$SITE/watch/tv/${t.id}/$s/$e",
                "$SITE/tv/${t.id}/$s/$e",
                "$SITE/embed/tv/${t.id}/$s/$e",
                "$SITE/tv/${t.id}"
            )
        } else {
            listOf(
                "$SITE/watch/movie/${t.id}",
                "$SITE/movie/${t.id}",
                "$SITE/embed/movie/${t.id}"
            )
        }
    }
}
