package com.lagradost.motphimss

import android.content.Context
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import java.net.URLEncoder

object SubtitleScraper {
    @Volatile
    var appContext: Context? = null

    suspend fun load(
        title: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val cleanTitle = title
            .substringBeforeLast("/")
            .split("/", "-", "_", ".", "?")
            .filter { it.length > 2 }
            .joinToString(" ")
            .trim()

        if (cleanTitle.isBlank()) return

        val vi = mutableListOf<SubtitleCandidate>()
        val en = mutableListOf<SubtitleCandidate>()

        runCatching {
            vi.addAll(fetchWyzie(cleanTitle, "vi"))
        }

        runCatching {
            vi.addAll(fetchSubdl(cleanTitle, "vi"))
        }

        runCatching {
            vi.addAll(fetchOpensubtitles(cleanTitle, "vi"))
        }

        if (vi.isEmpty()) {
            runCatching {
                en.addAll(fetchWyzie(cleanTitle, "en"))
            }

            runCatching {
                en.addAll(fetchSubdl(cleanTitle, "en"))
            }

            runCatching {
                en.addAll(fetchOpensubtitles(cleanTitle, "en"))
            }
        }

        val selected = (if (vi.isNotEmpty()) vi else en)
            .distinctBy { it.url }
            .take(2)

        selected.forEach { item ->
            runCatching {
                subtitleCallback(
                    SubtitleFile(
                        lang = item.lang,
                        url = item.url
                    )
                )
            }
        }
    }

    private data class SubtitleCandidate(
        val lang: String,
        val url: String
    )

    private suspend fun fetchWyzie(
        title: String,
        lang: String
    ): List<SubtitleCandidate> {
        val query = URLEncoder.encode(title, "UTF-8")
        val url = "https://api.wyziesub.com/v1/search?query=$query&lang=$lang"

        val body = app.get(
            url = url,
            headers = mapOf(
                "User-Agent" to "Mozilla/5.0",
                "Accept" to "application/json"
            ),
            timeout = 8L
        ).text

        val output = mutableListOf<SubtitleCandidate>()

        val urlRegex = Regex("""https?://[^"'\s]+?\.(?:srt|vtt|ass|ssa)(?:\?[^"'\s]*)?""", RegexOption.IGNORE_CASE)
        urlRegex.findAll(body).forEach { match ->
            output.add(SubtitleCandidate(lang, match.value.replace("\\/", "/")))
        }

        return output.take(2)
    }

    private suspend fun fetchSubdl(
        title: String,
        lang: String
    ): List<SubtitleCandidate> {
        val query = URLEncoder.encode(title, "UTF-8")
        val language = if (lang == "vi") "vi" else "en"
        val url = "https://api.subdl.com/api/v1/subtitles?film_name=$query&languages=$language"

        val body = app.get(
            url = url,
            headers = mapOf(
                "User-Agent" to "Mozilla/5.0",
                "Accept" to "application/json"
            ),
            timeout = 8L
        ).text

        val output = mutableListOf<SubtitleCandidate>()

        val urlRegex = Regex("""https?://[^"'\s]+?\.(?:srt|vtt|ass|ssa)(?:\?[^"'\s]*)?""", RegexOption.IGNORE_CASE)
        urlRegex.findAll(body).forEach { match ->
            output.add(SubtitleCandidate(lang, match.value.replace("\\/", "/")))
        }

        return output.take(2)
    }

    private suspend fun fetchOpensubtitles(
        title: String,
        lang: String
    ): List<SubtitleCandidate> {
        val query = URLEncoder.encode(title, "UTF-8")
        val language = if (lang == "vi") "vi" else "en"
        val url = "https://api.opensubtitles.com/api/v1/subtitles?query=$query&languages=$language"

        val body = app.get(
            url = url,
            headers = mapOf(
                "User-Agent" to "Motphimss CloudStream",
                "Accept" to "application/json"
            ),
            timeout = 8L
        ).text

        val output = mutableListOf<SubtitleCandidate>()

        val urlRegex = Regex("""https?://[^"'\s]+?\.(?:srt|vtt|ass|ssa)(?:\?[^"'\s]*)?""", RegexOption.IGNORE_CASE)
        urlRegex.findAll(body).forEach { match ->
            output.add(SubtitleCandidate(lang, match.value.replace("\\/", "/")))
        }

        return output.take(2)
    }
}
