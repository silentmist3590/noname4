package com.lagradost

import android.content.Context
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Extractor đa server cho nhdapi.com tương thích repo silentmist3590/noname4:
 * - Gọi trực tiếp NHD Stream API (Server-Sent Events) tại /stream/movie & /stream/tv kèm header x-vyla-key.
 * - Hỗ trợ Progressive boot: phát link H.264 trước, hoãn HEVC trên Android TV 7 (1GB RAM).
 * - Fallback HTML/JS/Packer/AES cho domain mirror tĩnh hoặc iframe.
 * - Phát hiện HLS, M3U8, MP4, MPD, TS và file đổi đuôi (.png/.jpg/.webp/.txt).
 */
class NhdApiExtractor : ExtractorApi() {
    override val name = "NhdApi"
    override val mainUrl = "https://nhdapi.com"
    override val requiresReferer = true

    private val mapper = jacksonObjectMapper()

    data class SseResult(val foundAny: Boolean, val apiKeyRequired: Boolean)

    private data class SseEntry(
        val url: String,
        val quality: String,
        val type: String,
        val isM3u8: Boolean?,
        val lang: String
    )

    companion object {
        @Volatile
        var appContext: Context? = null
    }

    suspend fun resolveViaSseStream(
        tmdbId: String,
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): SseResult = withContext(Dispatchers.IO) {
        val base = PluginPrefs.baseUrl.trimEnd('/')
        val sseUrl = NhdApiConfig.streamApiUrl(tmdbId, isTv, season, episode)
        val playerRef = NhdApiConfig.playerRefererUrl(tmdbId, isTv, season, episode)
        val subKey = PluginPrefs.nhdSubscriberKey.trim()

        val sseClient = CloudflareHelper.safeClient.newBuilder()
            .readTimeout(18, TimeUnit.SECONDS)
            .callTimeout(NhdApiConfig.SERVER_LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()

        val probeClient = CloudflareHelper.safeClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()

        // Gửi đầy đủ Sec-Fetch same-origin headers để truy cập SSE /stream/* không cần API key như trình duyệt
        val rb = Request.Builder()
            .url(sseUrl)
            .get()
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", CloudflareHelper.defaultUserAgent)
            .header("Referer", playerRef)
            .header("Origin", CloudflareHelper.normalizeOrigin(base).ifBlank { base })
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Site", "same-origin")

        if (subKey.isNotBlank()) {
            rb.header("x-vyla-key", subKey)
        }

        val token = PluginPrefs.customTokenHeader.trim()
        if (token.isNotBlank() && token.contains(":")) {
            val idx = token.indexOf(":")
            rb.header(token.substring(0, idx).trim(), token.substring(idx + 1).trim())
        }

        var foundAny = false
        var apiKeyRequired = false
        var sourceIndex = 0
        var verifiedCount = 0
        var skippedDead = 0
        var streamDone = false
        val startedAt = System.currentTimeMillis()
        val maxWaitMs = NhdApiConfig.SERVER_LOAD_TIMEOUT_MS
        val seenUrls = HashSet<String>()
        val deferredHevc = ArrayList<ExtractorLink>()

        val providerCounts = HashMap<String, Int>()

        fun probeHasVideo(url: String, headers: Map<String, String>, disguised: Boolean, isHls: Boolean, label: String): Boolean {
            return runCatching {
                val prb = Request.Builder().url(url).get()
                if (!isHls) prb.header("Range", "bytes=0-127")
                headers.forEach { (k, v) ->
                    if (!k.equals("Accept", ignoreCase = true) && !k.equals("Range", ignoreCase = true)) {
                        prb.header(k, v)
                    }
                }
                probeClient.newCall(prb.build()).execute().use { r ->
                    if (r.code !in 200..206) {
                        NhdApiLogger.i("LOAD_LINK", "Bỏ qua $label (HTTP ${r.code})")
                        return@use false
                    }
                    val ctype = r.header("Content-Type").orEmpty().lowercase()
                    if (ctype.contains("text/html") || ctype.contains("application/json")) {
                        NhdApiLogger.i("LOAD_LINK", "Bỏ qua $label (Content-Type=$ctype)")
                        return@use false
                    }

                    // Đọc tối đa 4KB nếu là HLS playlist, 128 byte nếu là MP4/binary
                    val maxRead = if (isHls || ctype.contains("mpegurl") || ctype.contains("m3u8")) 4096 else 128
                    val buf = ByteArray(maxRead)
                    var totalRead = 0
                    val stream = r.body?.byteStream() ?: return@use false
                    while (totalRead < maxRead) {
                        val n = stream.read(buf, totalRead, maxRead - totalRead)
                        if (n <= 0) break
                        totalRead += n
                    }
                    if (totalRead <= 0) return@use false

                    val head = String(buf, 0, totalRead, StandardCharsets.US_ASCII).trimStart()
                    if (head.startsWith("<!doctype", true) || head.startsWith("<html", true) || head.startsWith("{")) {
                        NhdApiLogger.i("LOAD_LINK", "Bỏ qua $label (HTML/JSON lỗi)")
                        return@use false
                    }

                    // Chặn lỗi 2008: file MKV/Matroska 4K Remux giả mạo video/mp4 (ví dụ HDHub/Streamrip 90GB!)
                    val isMkv = totalRead >= 4 &&
                        buf[0] == 0x1A.toByte() && buf[1] == 0x45.toByte() &&
                        buf[2] == 0xDF.toByte() && buf[3] == 0xA3.toByte()
                    val totalSize = r.header("Content-Range")?.substringAfter("/")?.toLongOrNull()
                        ?: r.header("Content-Length")?.toLongOrNull()
                        ?: -1L
                    val maxBytes = if (PluginPrefs.lowRamTvMode) 8_000_000_000L else 15_000_000_000L
                    if (totalSize > maxBytes) {
                        val gb = totalSize / 1_000_000_000L
                        NhdApiLogger.i("LOAD_LINK", "Bỏ qua $label (file quá lớn ${gb}GB -> tránh lỗi 2008/tràn RAM)")
                        return@use false
                    }
                    if (isMkv && totalSize > 4_000_000_000L) {
                        NhdApiLogger.i("LOAD_LINK", "Bỏ qua $label (MKV Remux nặng -> tránh lỗi 2008)")
                        return@use false
                    }
                    if (!isHls && totalSize in 1L..500_000L && !head.startsWith("#EXTM3U") && !head.contains("<MPD", true)) {
                        NhdApiLogger.i("LOAD_LINK", "Bỏ qua $label (file quá nhỏ ${totalSize}B)")
                        return@use false
                    }

                    // Chặn lỗi 2004 trên HLS: master #EXTM3U trả 200 nhưng child playlist trả 403 media-token-invalid (Anthra, ChillFlix)!
                    if (head.startsWith("#EXTM3U")) {
                        val firstChild = head.lineSequence()
                            .map { it.trim() }
                            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        if (!firstChild.isNullOrBlank()) {
                            val childUrl = when {
                                firstChild.startsWith("http", true) -> firstChild
                                firstChild.startsWith("/") -> runCatching {
                                    val u = URI(url)
                                    "${u.scheme}://${u.authority}$firstChild"
                                }.getOrDefault(firstChild)
                                else -> url.substringBefore("?").substringBeforeLast("/") + "/" + firstChild
                            }
                            val cb = Request.Builder().url(childUrl).get().header("Range", "bytes=0-63")
                            headers.forEach { (k, v) ->
                                if (!k.equals("Accept", ignoreCase = true) && !k.equals("Range", ignoreCase = true)) {
                                    cb.header(k, v)
                                }
                            }
                            val childOk = runCatching {
                                probeClient.newCall(cb.build()).execute().use { cr ->
                                    val cct = cr.header("Content-Type").orEmpty().lowercase()
                                    if (cr.code !in 200..206 || cct.contains("text/html") || cct.contains("application/json")) {
                                        NhdApiLogger.i("LOAD_LINK", "Bỏ qua $label (HLS child HTTP ${cr.code} $cct -> tránh lỗi 2004)")
                                        false
                                    } else true
                                }
                            }.getOrDefault(false)
                            if (!childOk) return@use false
                        }
                        return@use true
                    }

                    if (disguised) return@use true
                    ctype.contains("video/") ||
                        ctype.contains("mpegurl") ||
                        ctype.contains("m3u8") ||
                        ctype.contains("dash") ||
                        ctype.contains("octet-stream") ||
                        head.contains("<MPD", true) ||
                        head.contains("ftyp") ||
                        isMkv ||
                        buf[0] == 0x47.toByte()
                }
            }.getOrDefault(false)
        }

        try {
            sseClient.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty().take(500)
                    val errJson = runCatching { mapper.readTree(errBody) }.getOrNull()
                    val codeTag = errJson?.path("code")?.asText("").orEmpty()
                    val errMsg = errJson?.path("error")?.asText("").orEmpty().ifBlank { errBody.ifBlank { "HTTP ${resp.code}" } }
                    if (codeTag == "api-key-required" || resp.code == 401) {
                        apiKeyRequired = true
                        NhdApiLogger.reportError(
                            "LOAD_LINK",
                            "NHDAPI yêu cầu x-vyla-key (VYLA-AF-XXXX-XXXX). Hãy nhập trong Cài đặt plugin hoặc NhdApiConfig.NHD_SUBSCRIBER_KEY. ($errMsg)"
                        )
                    } else {
                        NhdApiLogger.stage("LOAD_LINK", "SSE HTTP ${resp.code}: $errMsg url=$sseUrl")
                    }
                    return@withContext SseResult(false, apiKeyRequired)
                }

                val body = resp.body ?: return@withContext SseResult(false, false)
                NhdApiLogger.stage("LOAD_LINK", "SSE connected HTTP ${resp.code} url=$sseUrl")

                BufferedReader(InputStreamReader(body.byteStream(), StandardCharsets.UTF_8)).use { reader ->
                    val dataBuf = StringBuilder()

                    while (true) {
                        val line = reader.readLine()
                        if (line != null && line.isNotEmpty()) {
                            if (line.startsWith("data:")) {
                                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                dataBuf.append(line.substring(5).trimStart())
                            }
                            continue
                        }

                        if (dataBuf.isNotEmpty()) {
                            val payload = dataBuf.toString().trim()
                            dataBuf.setLength(0)
                            val event = if (payload.isNotEmpty()) runCatching { mapper.readTree(payload) }.getOrNull() else null
                            if (event != null) when (event.path("type").asText("")) {
                                "meta" -> {
                                    val subs = event.path("subtitles")
                                    if (subs.isArray) {
                                        var subIdx = 0
                                        for (t in subs) {
                                            val rawSubUrl = t.path("file").asText("").ifBlank { t.path("url").asText("") }.trim()
                                            if (!rawSubUrl.startsWith("http")) continue
                                            val subUrl = NhdApiSubtitles.appendSubExtFragment(rawSubUrl, t.path("type").asText("vtt"), t.path("source").asText(""))
                                            subIdx++
                                            val label = t.path("label").asText("").ifBlank { t.path("lang").asText("Server #$subIdx") }
                                            subtitleCallback(NhdApiSubtitles.makeSubtitleFile(label, subUrl))
                                        }
                                        if (subIdx > 0) NhdApiLogger.stage("SUBTITLE", "NHD SSE meta trả $subIdx phụ đề server")
                                    }
                                }
                                "source" -> {
                                    val raw = event.path("source")
                                    if (!raw.isMissingNode && raw.isObject) {
                                        val providerLabel = raw.path("label").asText("").ifBlank { raw.path("source").asText("NHD Server") }
                                        val baseProvider = providerLabel.substringBefore(" ").lowercase()
                                        if ((providerCounts[baseProvider] ?: 0) >= 2) {
                                            continue
                                        }
                                        val isHevc = raw.path("hevc").asBoolean(false)
                                        val langTag = raw.path("language").asText("").trim()
                                        val rawType = raw.path("type").asText("")
                                        val rawIsM3u8 = if (raw.has("isM3U8")) raw.path("isM3U8").asBoolean(false) else null

                                        val rawHeaders = LinkedHashMap<String, String>()
                                        val hdrNode = raw.path("headers")
                                        if (hdrNode.isObject) {
                                            val fields = hdrNode.fields()
                                            while (fields.hasNext()) {
                                                val e = fields.next()
                                                val v = e.value.asText("").trim()
                                                if (v.isNotBlank()) rawHeaders[e.key] = v
                                            }
                                        }

                                        val entries = ArrayList<SseEntry>()
                                        fun normalizeStreamUrl(u: String): String? {
                                            val t = u.trim()
                                            return when {
                                                t.startsWith("http") -> t
                                                t.startsWith("/") -> "$base$t"
                                                else -> null
                                            }
                                        }
                                        normalizeStreamUrl(raw.path("url").asText(""))?.let {
                                            entries.add(SseEntry(it, raw.path("quality").asText(""), rawType, rawIsM3u8, langTag))
                                        }
                                        val allUrls = raw.path("allUrls")
                                        if (allUrls.isArray) {
                                            for (u in allUrls) {
                                                val uUrl = normalizeStreamUrl(u.path("url").asText("")) ?: continue
                                                val uIsM3u8 = if (u.has("isM3U8")) u.path("isM3U8").asBoolean(false) else rawIsM3u8
                                                entries.add(SseEntry(
                                                    uUrl,
                                                    u.path("quality").asText("").ifBlank { raw.path("quality").asText("") },
                                                    u.path("type").asText("").ifBlank { rawType },
                                                    uIsM3u8,
                                                    u.path("language").asText("").ifBlank { langTag }
                                                ))
                                            }
                                        }

                                        for (entry in entries) {
                                            if (System.currentTimeMillis() - startedAt >= maxWaitMs) break
                                            if ((providerCounts[baseProvider] ?: 0) >= 2) break
                                            if (!seenUrls.add(entry.url)) continue
                                            sourceIndex++
                                            val declared = entry.type.lowercase()
                                            val disguised = NhdApiLocalProxy.isDisguisedUrl(entry.url)
                                            val lowerUrl = entry.url.lowercase()
                                            val linkType = when {
                                                declared == "dash" || lowerUrl.contains(".mpd") -> ExtractorLinkType.DASH
                                                disguised -> ExtractorLinkType.M3U8
                                                declared == "mp4" || declared == "file" || declared == "progressive" ->
                                                    if (lowerUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                                declared.contains("hls") || declared.contains("m3u8") || declared.contains("mpegurl") || entry.isM3u8 == true || lowerUrl.contains(".m3u8") ->
                                                    ExtractorLinkType.M3U8
                                                else -> NhdApiLocalProxy.detectLinkType(entry.url)
                                            }

                                            val mergedHeaders = CloudflareHelper.buildHeaders(playerRef, entry.url, rawHeaders)
                                                .filterKeys { !it.equals("Accept", ignoreCase = true) }

                                            // Kiểm tra sâu: HTTP 200/206, chặn MKV/file >8-15GB (lỗi 2008), và kiểm tra child HLS playlist (lỗi 2004)
                                            val isHls = linkType == ExtractorLinkType.M3U8
                                            if (!probeHasVideo(entry.url, mergedHeaders, disguised, isHls, providerLabel)) {
                                                skippedDead++
                                                continue
                                            }

                                            val finalUrl = if (disguised) {
                                                NhdApiLocalProxy.wrapUrl(entry.url, mergedHeaders, "application/vnd.apple.mpegurl")
                                            } else {
                                                entry.url
                                            }
                                            val hostTag = runCatching { URI(entry.url).host?.substringBefore(".")?.uppercase() }.getOrNull() ?: "CDN"
                                            val extTag = when {
                                                disguised -> "Proxy"
                                                linkType == ExtractorLinkType.M3U8 -> "HLS"
                                                linkType == ExtractorLinkType.DASH -> "DASH"
                                                else -> "MP4"
                                            }
                                            val qVal = guessQuality(entry.quality.ifBlank { entry.url })
                                            val qLabel = entry.quality.ifBlank { qualityLabel(qVal) }
                                            val hevcTag = if (isHevc) " HEVC" else ""
                                            val langSuffix = if (entry.lang.isNotBlank()) " (${entry.lang})" else ""
                                            val displayName = "$providerLabel [$hostTag · $extTag] $qLabel$hevcTag$langSuffix"

                                            val link = newExtractorLink(
                                                source = providerLabel,
                                                name = displayName,
                                                url = finalUrl,
                                                type = linkType
                                            ) {
                                                this.referer = mergedHeaders["Referer"] ?: playerRef
                                                this.headers = mergedHeaders
                                                this.quality = qVal
                                            }

                                            verifiedCount++
                                            providerCounts[baseProvider] = (providerCounts[baseProvider] ?: 0) + 1
                                            if (PluginPrefs.lowRamTvMode && (isHevc || qVal >= Qualities.P2160.value)) {
                                                deferredHevc.add(link)
                                            } else {
                                                foundAny = true
                                                callback(link)
                                            }
                                            NhdApiLogger.stage("LOAD_LINK", "Server OK #$verifiedCount: $displayName")
                                            if (verifiedCount >= 12) break
                                        }
                                    }
                                }
                                "done" -> {
                                    streamDone = true
                                    val total = event.path("total").asInt(sourceIndex)
                                    NhdApiLogger.stage("LOAD_LINK", "SSE done total=$total ok=$verifiedCount skipped=$skippedDead")
                                }
                            }
                        }

                        val elapsed = System.currentTimeMillis() - startedAt
                        if (line == null || streamDone || elapsed >= maxWaitMs || verifiedCount >= 12) break
                    }
                }
            }

            if (deferredHevc.isNotEmpty()) {
                deferredHevc.forEach {
                    foundAny = true
                    callback(it)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            NhdApiLogger.stage("ERROR", "SSE lỗi $sseUrl", e)
        }
        SseResult(foundAny, apiKeyRequired)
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
                subtitleCallback(NhdApiSubtitles.makeSubtitleFile(lang, subUrl))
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
