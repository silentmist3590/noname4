package com.lagradost

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.Locale

object VidBoxSubtitleCat {
    private const val BASE = "https://www.subtitlecat.com"
    private const val MAX_DETAIL_PAGES = 2
    private const val MAX_SUBTITLES = 2

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 9; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private data class SearchCandidate(
        val title: String,
        val url: String,
        val score: Int
    )

    private data class FoundSubtitle(
        val language: String,
        val label: String,
        val url: String
    )

    private fun normalize(value: String): String {
        return value.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun scoreCandidate(title: String, year: Int?, season: Int?, episode: Int?, candidate: String): Int {
        val wanted = normalize(title).split(" ").filter { it.length > 1 }.toSet()
        val foundText = normalize(candidate)
        var score = wanted.count { foundText.contains(it) } * 10
        if (wanted.isNotEmpty() && wanted.all { foundText.contains(it) }) score += 25
        if (year != null && candidate.contains(year.toString())) score += 20
        if (season != null && episode != null) {
            val compact = candidate.uppercase(Locale.ROOT).replace(Regex("""[^A-Z0-9]"""), "")
            val s1 = "S" + season.toString().padStart(2, '0') + "E" + episode.toString().padStart(2, '0')
            val s2 = "S" + season + "E" + episode
            if (compact.contains(s1) || compact.contains(s2)) score += 40
        }
        return score
    }

    private fun getCandidates(doc: Document, title: String, year: Int?, season: Int?, episode: Int?): List<SearchCandidate> {
        val candidates = LinkedHashMap<String, SearchCandidate>()
        val anchors = doc.select("table a[href*='/subs/'][href$='.html'], a[href*='/subs/'][href$='.html']")
        for (anchor in anchors) {
            val href = anchor.absUrl("href")
            if (href.isBlank()) continue
            val name = anchor.text().trim().ifBlank { anchor.attr("href") }
            val score = scoreCandidate(title, year, season, episode, name)
            if (score <= 0) continue
            candidates[href] = SearchCandidate(name, href, score)
        }
        return candidates.values.sortedByDescending { it.score }.take(MAX_DETAIL_PAGES)
    }

    private fun parseSubtitles(doc: Document): List<FoundSubtitle> {
        val out = ArrayList<FoundSubtitle>()
        for (entry in doc.select(".sub-single")) {
            val language = entry.selectFirst("img.flag")?.attr("alt")?.trim()?.lowercase().orEmpty()
            if (language != "vi" && language != "en") continue
            val link = entry.selectFirst("a[href$='.srt'], a[href*='.srt']") ?: continue
            val url = link.absUrl("href")
            if (url.isBlank() || !url.startsWith("https://www.subtitlecat.com/")) continue
            val label = if (language == "vi") "Tiếng Việt" else "English"
            out.add(FoundSubtitle(language, label, url))
        }
        return out.distinctBy { it.url }
    }

    suspend fun fetch(
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return

        val episodeTag = if (season != null && episode != null) {
            " S" + season.toString().padStart(2, '0') + "E" + episode.toString().padStart(2, '0')
        } else {
            ""
        }
        val searchTitles = listOf(
            cleanTitle + (if (year != null) " " + year else "") + episodeTag,
            cleanTitle + (if (year != null) " " + year else "")
        ).distinct()

        var candidates = emptyList<SearchCandidate>()
        var searchUrl = ""
        for (searchTitle in searchTitles) {
            searchUrl = BASE + "/index.php?search=" + URLEncoder.encode(searchTitle, "UTF-8") + "&show=40"
            val searchDoc = try {
                app.get(searchUrl, headers = headers, timeout = 5L).document
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            candidates = getCandidates(searchDoc, cleanTitle, year, season, episode)
            if (candidates.isNotEmpty()) break
        }
        if (candidates.isEmpty()) return

        val vietnamese = LinkedHashMap<String, FoundSubtitle>()
        val english = LinkedHashMap<String, FoundSubtitle>()

        for (candidate in candidates) {
            val detailDoc = try {
                app.get(candidate.url, headers = headers + mapOf("Referer" to searchUrl), timeout = 5L).document
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }

            for (subtitle in parseSubtitles(detailDoc)) {
                if (subtitle.language == "vi") vietnamese.putIfAbsent(subtitle.url, subtitle)
                if (subtitle.language == "en") english.putIfAbsent(subtitle.url, subtitle)
            }
            if (vietnamese.size >= MAX_SUBTITLES) break
        }

        val selected = if (vietnamese.isNotEmpty()) {
            vietnamese.values.take(MAX_SUBTITLES)
        } else {
            english.values.take(MAX_SUBTITLES)
        }

        selected.forEach { subtitle ->
            runCatching {
                subtitleCallback.invoke(SubtitleFile("[SubtitleCat] " + subtitle.label, subtitle.url))
            }
        }
    }
}
