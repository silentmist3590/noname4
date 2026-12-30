package com.lagradost

object WatchaConfig {
    const val SITE = "https://www.watcha.fun"
    const val TMDB_API = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    const val TMDB_KEY = "c3d997893bf55c01f39f821b53781547"
    const val TMDB_LANG = "en-US"
    const val TMDB_IMG_W500 = "https://image.tmdb.org/t/p/w500"
    const val TMDB_IMG_W1280 = "https://image.tmdb.org/t/p/w1280"

    const val SNIFF_TIMEOUT_MS = 22_000L
    const val SNIFF_GRACE_MS = 4_000L
    const val MAX_LINKS = 4
    const val MAX_SUBS_PER_LANG = 2
    const val MAX_WEB_SUBS = 4

    data class Target(
        val isTv: Boolean,
        val id: String,
        val season: Int? = null,
        val episode: Int? = null
    )

    private val WATCH_TV_RE = Regex("""/watch/(\d+)/season/(\d+)/episode/(\d+)""", RegexOption.IGNORE_CASE)
    private val WATCH_MOVIE_RE = Regex("""/watch/(\d+)(?:[/?#]|$)""", RegexOption.IGNORE_CASE)
    private val STD_RE = Regex("""(?:watch/)?(movie|tv)[/:](\d+)(?:[/:](\d+)[/:](\d+))?""", RegexOption.IGNORE_CASE)

    fun parseTarget(data: String): Target? {
        WATCH_TV_RE.find(data)?.let { m ->
            return Target(
                isTv = true,
                id = m.groupValues[1],
                season = m.groupValues[2].toIntOrNull(),
                episode = m.groupValues[3].toIntOrNull()
            )
        }
        WATCH_MOVIE_RE.find(data)?.let { m ->
            return Target(isTv = false, id = m.groupValues[1])
        }
        val m = STD_RE.find(data) ?: return null
        return Target(
            isTv = m.groupValues[1].equals("tv", ignoreCase = true),
            id = m.groupValues[2],
            season = m.groupValues[3].toIntOrNull(),
            episode = m.groupValues[4].toIntOrNull()
        )
    }

    /** Đường dẫn player chính thức của watcha.fun */
    fun watchUrl(t: Target): String {
        return if (t.isTv) {
            val s = t.season ?: 1
            val e = t.episode ?: 1
            "$SITE/watch/${t.id}/season/$s/episode/$e"
        } else {
            "$SITE/watch/${t.id}"
        }
    }
}
