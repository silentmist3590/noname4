package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI

/**
 * Extractor đa server cho nhdapi.com tương thích repo silentmist3590/noname4:
 * - Sử dụng appContext từ NhdApiPlugin để chạy WebView fallback khi cần.
 * - Phát hiện HLS, M3U8, MP4, MPD, TS và file đổi đuôi (.png/.jpg/.webp/.txt).
 */
class NhdApiExtractor : ExtractorApi() {
    override val name = "NhdApi"
    override val mainUrl = "https://nhdapi.com"
    override val requiresReferer = true

    companion object {
        @Volatile
        var appContext: Context? = null
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val ref = referer?.takeIf { it.isNotBlank() } ?: "${PluginPrefs.baseUrl}/"
        val (status, html) = CloudflareHelper.getWithBypass(appContext, url, ref)
        NhdApiLogger.stage("LOAD_LINK", "NhdApiExtractor HTTP $status url=$url len=${html.length}")
        if (html.isBlank()) return

        val extractedUrls = LinkedHashSet<String>()
        Regex("""(https?://[^"'\s<>\\]+\.(?:m3u8|mp4|mpd|ts|png|jpg|jpeg|webp|txt)(?:\?[^"'\s<>\\]*)?)""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { extractedUrls.add(it.value.replace("\\/", "/")) }

        extractedUrls.addAll(NhdApiCrypto.autoExtractHiddenUrls(
            html, listOf(PluginPrefs.nhdSubscriberKey).filter { it.isNotBlank() }
        ))

        Regex("""["'](https?://[^"'\s]+\.(?:vtt|srt)(?:\?[^"'\s]*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEachIndexed { idx, m ->
                val subUrl = m.groupValues[1].replace("\\/", "/")
                val lang = if (subUrl.contains("vi", ignoreCase = true)) "Vietnamese (Server)" else "Server Sub #${idx + 1}"
                subtitleCallback(newSubtitleFile(lang, subUrl))
            }

        val sorted = if (PluginPrefs.lowRamTvMode) {
            extractedUrls.sortedBy { u ->
                when {
                    u.contains("720") -> 0
                    u.contains("1080") -> 1
                    u.contains("480") -> 2
                    u.contains("2160") || u.contains("4k", ignoreCase = true) -> 4
                    else -> 3
                }
            }
        } else extractedUrls.toList()

        sorted.forEachIndexed { idx, streamUrl ->
            val headers = CloudflareHelper.buildHeaders(ref, streamUrl)
            val disguised = NhdApiLocalProxy.isDisguisedUrl(streamUrl)
            val linkType = NhdApiLocalProxy.detectLinkType(streamUrl)
            val finalUrl = if (disguised || true) {
                NhdApiLocalProxy.wrapUrl(streamUrl, headers, if (disguised) "application/vnd.apple.mpegurl" else "")
            } else streamUrl

            val hostTag = runCatching { URI(streamUrl).host?.substringBefore(".")?.uppercase() }.getOrNull() ?: "CDN"
            val extTag = when {
                disguised -> "Proxy-Disguised"
                linkType == ExtractorLinkType.M3U8 -> "HLS"
                linkType == ExtractorLinkType.DASH -> "DASH"
                else -> "MP4"
            }
            val qVal = guessQuality(streamUrl)
            val qLabel = qualityLabel(qVal)

            callback(
                newExtractorLink(
                    source = name,
                    name = "Server ${idx + 1} [$hostTag · $extTag] $qLabel",
                    url = finalUrl,
                    type = linkType
                ) {
                    this.referer = ref
                    this.headers = headers
                    this.quality = qVal
                }
            )
            NhdApiLogger.stage("LOAD_LINK", "Emit Server ${idx + 1} [$hostTag · $extTag] $qLabel")
        }
    }

    private fun guessQuality(url: String): Int {
        val m = Regex("(2160|1440|1080|720|480|360)p?", RegexOption.IGNORE_CASE).find(url)
        if (m != null) return getQualityFromName(m.groupValues[1])
        return if (url.contains("4k", ignoreCase = true)) Qualities.P2160.value else Qualities.Unknown.value
    }

    private fun qualityLabel(q: Int): String = when (q) {
        Qualities.P2160.value -> "4K"
        Qualities.P1440.value -> "1440p"
        Qualities.P1080.value -> "1080p"
        Qualities.P720.value -> "720p"
        Qualities.P480.value -> "480p"
        Qualities.P360.value -> "360p"
        else -> "Auto"
    }
}
