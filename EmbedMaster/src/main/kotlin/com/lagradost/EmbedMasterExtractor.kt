package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

class EmbedMasterExtractor {
    companion object {
        @Volatile var appContext: Context? = null
        const val EMBED_BASE = "https://embedmaster.link"
        const val UA = "Mozilla/5.0 (Linux; Android 7.0; SM-T500) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108.0.0.0 Safari/537.36"
    }

    private data class EmbedTarget(
        val url: String,
        val isTv: Boolean
    )

    private fun parseEmbedTarget(data: String): EmbedTarget? {
        val value = data.trim()

        if (value.startsWith("embedmaster:movie:")) {
            val id = value.removePrefix("embedmaster:movie:")
                .substringBefore(":")
                .takeWhile { it.isLetterOrDigit() || it == '-' }
            if (id.isBlank()) return null

            return EmbedTarget(
                "$EMBED_BASE/movie/$id?skin=onyx&welcome_page=off&autoplay=on",
                false
            )
        }

        if (value.startsWith("embedmaster:tv:")) {
            val parts = value.split(":")
            val id = parts.getOrNull(2)
                ?.takeWhile { it.isLetterOrDigit() || it == '-' }
                .orEmpty()
            val season = parts.getOrNull(3)?.toIntOrNull()
            val episode = parts.getOrNull(4)?.toIntOrNull()
            if (id.isBlank() || season == null || episode == null || season < 0 || episode < 1) {
                return null
            }

            return EmbedTarget(
                "$EMBED_BASE/tv/$id/$season/$episode?skin=onyx&welcome_page=off&autoplay=on",
                true
            )
        }

        // Keep compatibility with older plugin data that stored a full embed URL.
        if (value.startsWith("https://embedmaster.link/movie/") ||
            value.startsWith("https://embedmaster.link/tv/")
        ) {
            return EmbedTarget(value, value.contains("/tv/"))
        }

        return null
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val target = parseEmbedTarget(data) ?: return@withContext false
        val headers = mapOf(
            "Referer" to "$EMBED_BASE/",
            "User-Agent" to UA
        )

        // The embed page is JavaScript-driven; a static scan may return no media
        // URL. Keep the documented player URL as a fallback if sniffing fails.
        val mediaUrls = runCatching {
            val doc = Jsoup.connect(target.url)
                .headers(headers)
                .timeout(15000)
                .get()

            val regex = Regex(
                """https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""",
                RegexOption.IGNORE_CASE
            )
            regex.findAll(doc.html())
                .map { it.value.trimEnd(',', ')', ';', '"', '\'') }
                .distinct()
                .take(10)
                .toList()
        }.getOrDefault(emptyList())

        if (mediaUrls.isNotEmpty()) {
            mediaUrls.forEachIndexed { index, mediaUrl ->
                val linkName = if (target.isTv) {
                    "EmbedMaster TV " + (index + 1)
                } else {
                    "EmbedMaster " + (index + 1)
                }
                callback(
                    newExtractorLink(
                        "EmbedMaster",
                        linkName,
                        mediaUrl,
                        null
                    ) {
                        referer = target.url
                        quality = 1080
                        this.headers = headers
                    }
                )
            }
            return@withContext true
        }

        val fallbackName = if (target.isTv) {
            "EmbedMaster TV (WebView)"
        } else {
            "EmbedMaster (WebView)"
        }
        callback(
            newExtractorLink(
                "EmbedMaster",
                fallbackName,
                target.url,
                null
            ) {
                referer = "$EMBED_BASE/"
                quality = 0
                this.headers = headers
            }
        )
        true
    }
}
