package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import java.net.URI
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class NxshaExtractor {

    companion object {
        private const val TAG = "Extractor"
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

        @Volatile
        var appContext: Context? = null

        @Volatile
        var userAgent: String = ""

        private val SUB_SKIP_RE = Regex("""(?:thumb|sprite|preview|storyboard|bif|seek)""", RegexOption.IGNORE_CASE)
        private val SUB_EXT_RE = Regex("""\.(?:vtt|srt|ass)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
        private val MEDIA_EXT_RE = Regex("""\.(?:m3u8|mpd)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
        private val HLS_SUB_LINE_RE = Regex("""#EXT-X-MEDIA:[^\r\n]*TYPE=SUBTITLES[^\r\n]*""", RegexOption.IGNORE_CASE)
        private val ATTR_URI_RE = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
        private val ATTR_NAME_RE = Regex("""NAME="([^"]+)"""", RegexOption.IGNORE_CASE)
        private val ATTR_LANG_RE = Regex("""LANGUAGE="([^"]+)"""", RegexOption.IGNORE_CASE)
        private val DASH_TEXT_AS_RE = Regex(
            """<AdaptationSet\b([^>]*?(?:contentType="text"|mimeType="text/(?:vtt|srt|xml)")[^>]*)>(.*?)</AdaptationSet>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val BASE_URL_RE = Regex("""<BaseURL[^>]*>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
        private val DASH_LANG_RE = Regex("""\blang="([^"]+)"""", RegexOption.IGNORE_CASE)
        private val LABEL_HEIGHT_RE = Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)

        private const val SNIFF_HELPER_JS = """
            (function() {
                try {
                    var bridge = window.NxshaBridge;
                    if (!bridge) return;
                    var tracks = document.querySelectorAll('track[src]');
                    for (var i = 0; i < tracks.length; i++) {
                        var t = tracks[i];
                        var src = t.src || t.getAttribute('src');
                        if (src) bridge.onSub(src, t.getAttribute('label') || t.getAttribute('srclang') || '');
                    }
                    var vids = document.querySelectorAll('video, source');
                    for (var j = 0; j < vids.length; j++) {
                        var v = vids[j];
                        var m = v.currentSrc || v.src || v.getAttribute('src');
                        if (m && (m.indexOf('.m3u8') !== -1 || m.indexOf('.mpd') !== -1)) bridge.onMedia(m);
                    }
                    var btns = document.querySelectorAll('button.vjs-big-play-button, .jw-icon-display, .play-btn, [aria-label*="play" i], .plyr__control--overlaid');
                    for (var k = 0; k < btns.length; k++) {
                        try { btns[k].click(); } catch (_e) {}
                    }
                } catch (_err) {}
            })();
        """
    }

    private data class WebSub(val url: String, val label: String)
    private data class Sniffed(val media: Set<String>, val subs: List<WebSub>, val cloudflareHit: Boolean)
    private data class Source(val label: String, val url: String)
    private data class HlsVariant(val infLine: String, val absUrl: String, val height: Int, val bandwidth: Long)

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val target = NxshaConfig.parseTarget(data)
        if (target == null || (target.isTv && (target.season == null || target.episode == null))) {
            NxshaLogger.reportError(TAG, "data không hợp lệ: $data")
            return@withContext false
        }
        val id = target.id
        val s = target.season
        val e = target.episode
        NxshaLogger.i(TAG, "Bắt đầu: tv=${target.isTv} id=$id s=$s e=$e")

        val subsJob = async(Dispatchers.IO) {
            try {
                NxshaSubtitles.fetch(id, target.isTv, s, e)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                NxshaLogger.w(TAG, "Subtitles lỗi: ${ex.message}")
                emptyList()
            } catch (ex: LinkageError) {
                NxshaLogger.w(TAG, "Subtitles không tương thích API: ${ex.message}")
                emptyList()
            }
        }

        val seen = HashSet<String>()
        val emittedSubUrls = Collections.synchronizedSet(HashSet<String>())
        var emitted = 0

        // Bước 1: API (nhanh, chạy song song các provider; tự bỏ qua nhanh nếu passphrase không khớp)
        val apiSources = try {
            NxshaApi.fetchMediaSources(id, target.isTv, s, e)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            NxshaLogger.w(TAG, "API lỗi: ${ex.message}")
            emptyList()
        }

        for (src in apiSources) {
            if (!seen.add(src.url)) continue
            val nameSource = src.displayName.takeIf { it.isNotBlank() && it.trim().lowercase() !in genericLabels }
                ?: src.provider
            val tag = buildSourceTag(nameSource, src.label, src.url)
            emitted += emitStream(src.url, tag, src.type, src.headers, emittedSubUrls, subtitleCallback, callback)
        }
        NxshaLogger.i(TAG, "Sau bước API: $emitted link sống")

        // Bước 2: WebView sniff dự phòng khi API không có link sống (ví dụ sai passphrase)
        if (emitted == 0) {
            val sources = listOf(Source("Auto", NxshaConfig.plainEmbedUrl(id, target.isTv, s, e))) +
                NxshaConfig.SERVERS.take(NxshaConfig.MAX_SERVERS).map { srv ->
                    Source(srv, NxshaConfig.embedUrl(id, target.isTv, s, e, srv))
                } + Source("Watch", NxshaConfig.watchUrl(id, target.isTv, s, e))

            for ((idx, src) in sources.withIndex()) {
                if (emitted >= 2 || (emitted >= 1 && idx >= 2)) break
                val sniffed = try {
                    sniffPage(src.url)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    NxshaLogger.w(TAG, "Sniff ${src.label} lỗi: ${ex.message}")
                    continue
                }

                val webSubs = sniffed.subs.filter { emittedSubUrls.add(it.url) }.take(NxshaConfig.MAX_WEB_SUBS)
                for (sub in webSubs) {
                    safeEmitSub(subtitleCallback, webSubLabel(sub.label, sub.url), sub.url)
                }

                if (sniffed.media.isEmpty()) {
                    val cfNote = if (sniffed.cloudflareHit) " (có dấu hiệu Cloudflare)" else ""
                    NxshaLogger.w(TAG, "${src.label}: không bắt được m3u8/mpd$cfNote")
                    continue
                }
                for (m in sniffed.media) {
                    if (seen.add(m)) {
                        val cleanWebLabel = buildWebSourceTag(src.label, m)
                        emitted += emitStream(m, cleanWebLabel, "", emptyMap(), emittedSubUrls, subtitleCallback, callback)
                    }
                }
            }
        }

        subsJob.await().forEach { safeEmitSubFile(subtitleCallback, it) }

        if (emitted == 0) {
            NxshaLogger.reportError(TAG, "Không lấy được link phát nào cho $data")
        }
        emitted > 0
    }

    private fun safeEmitSub(subtitleCallback: (SubtitleFile) -> Unit, label: String, url: String) {
        if (url.isBlank()) return
        try {
            subtitleCallback(SubtitleFile(label, url))
        } catch (e: LinkageError) {
            NxshaLogger.w(TAG, "Không gửi được phụ đề ($label): ${e.message}")
        } catch (_: Exception) {
        }
    }

    private fun safeEmitSubFile(subtitleCallback: (SubtitleFile) -> Unit, file: SubtitleFile) {
        try {
            subtitleCallback(file)
        } catch (e: LinkageError) {
            NxshaLogger.w(TAG, "Không gửi được phụ đề (${file.lang}): ${e.message}")
        } catch (_: Exception) {
        }
    }

    private val genericLabels = setOf(
        "api", "nxsha", "nxsha api", "auto", "default", "hls", "dash", "mpd", "m3u8", "unknown", "video", "stream", "direct", "watch"
    )

    private fun prettyProvider(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains(" - ") || trimmed.contains("-[")) {
            return trimmed
        }
        return when (trimmed.lowercase()) {
            "streamflix" -> "StreamFlix"
            "multi-bill", "multibill" -> "Multi-Bill"
            "mahalala" -> "Mahalala"
            "castvid" -> "CastVid"
            "nitro" -> "Nitro"
            "awsply" -> "AwsPly"
            "stremfx" -> "StremFx"
            "purewave" -> "PureWave"
            "vixo" -> "Vixo"
            "stvvid" -> "Stvvid"
            "xuhd" -> "Xuhd"
            "zoko" -> "Zoko"
            "animevid" -> "AnimeVid"
            "hindi" -> "Hindi"
            "" -> "Web"
            else -> trimmed.replaceFirstChar { it.uppercase() }
        }
    }

    private fun extractHostTag(url: String): String {
        val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
            .lowercase()
            .removePrefix("www.")
        if (host.isBlank() || host == "127.0.0.1" || host == "localhost") return ""
        val parts = host.split('.').filter { it.isNotBlank() }
        return when {
            parts.size >= 3 && parts.takeLast(2).joinToString(".") in setOf("workers.dev", "pages.dev", "cloudfront.net") ->
                "${parts[0]}.${parts[parts.size - 2]}"
            parts.size >= 2 -> parts[parts.size - 2]
            else -> host
        }.take(24)
    }

    private fun buildSourceTag(provider: String, label: String, url: String): String {
        val p = prettyProvider(provider)
        val lbl = label.trim()
        val isGeneric = lbl.isBlank() || lbl.lowercase() in genericLabels
        return when {
            !isGeneric -> "$p · $lbl"
            extractHostTag(url).isNotBlank() -> "$p (${extractHostTag(url)})"
            else -> p
        }
    }

    private fun buildWebSourceTag(serverLabel: String, url: String): String {
        val hostTag = extractHostTag(url)
        val cleanServer = prettyProvider(serverLabel)
        val isGenericServer = serverLabel.trim().lowercase() in genericLabels
        return when {
            isGenericServer && hostTag.isNotBlank() -> "Web ($hostTag)"
            isGenericServer -> "Web"
            hostTag.isNotBlank() && !cleanServer.equals(hostTag, ignoreCase = true) -> "$cleanServer ($hostTag)"
            else -> cleanServer
        }
    }

    private fun currentUa(): String = userAgent.ifBlank { DEFAULT_UA }

    private suspend fun emitStream(
        url: String,
        label: String,
        hintType: String,
        customHeaders: Map<String, String>,
        emittedSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val hint = hintType.trim().lowercase()
        val pathNoQuery = url.substringBefore('#').substringBefore('?')
        val isHlsHint = hint == "m3u8" || hint == "hls" || hint.contains("mpegurl")
        val isDashHint = hint == "mpd" || hint.contains("dash")
        val isVideoHint = hint == "mp4" || hint == "video" || hint == "webm" || hint.startsWith("video/")
        val isDashUrl = pathNoQuery.endsWith(".mpd", ignoreCase = true) || url.contains(".mpd?", ignoreCase = true)
        val isVideoUrl = pathNoQuery.endsWith(".mp4", ignoreCase = true) ||
            pathNoQuery.endsWith(".webm", ignoreCase = true) ||
            pathNoQuery.endsWith(".mkv", ignoreCase = true) ||
            url.contains(".mp4?", ignoreCase = true) ||
            url.contains(".webm?", ignoreCase = true)
        return when {
            isDashHint || (!isHlsHint && !isVideoHint && isDashUrl) ->
                emitDash(url, label, customHeaders, emittedSubUrls, subtitleCallback, callback)
            isVideoHint || (!isHlsHint && isVideoUrl) ->
                emitVideo(url, label, customHeaders, callback)
            else ->
                emitHls(url, label, customHeaders, emittedSubUrls, subtitleCallback, callback)
        }
    }

    private fun parseHeightFromText(text: String): Int =
        LABEL_HEIGHT_RE.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 240..4320 } ?: 0

    private fun mergeVideoHeaders(customHeaders: Map<String, String>): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        fun putIgnoreCase(k: String, v: String) {
            val existing = merged.keys.firstOrNull { it.equals(k, ignoreCase = true) }
            if (existing != null) merged.remove(existing)
            merged[k] = v
        }
        putIgnoreCase("Origin", NxshaConfig.SITE)
        putIgnoreCase("Referer", "${NxshaConfig.SITE}/")
        putIgnoreCase("User-Agent", currentUa())
        for ((k, v) in customHeaders) {
            if (k.isNotBlank() && v.isNotBlank()) putIgnoreCase(k.trim(), v.trim())
        }
        return merged
    }

    private suspend fun emitVideo(
        url: String,
        label: String,
        customHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val headers = mergeVideoHeaders(customHeaders)
        val ref = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            ?: "${NxshaConfig.SITE}/"
        val h = parseHeightFromText(label).takeIf { it > 0 } ?: parseHeightFromText(url)
        val qLabel = if (h > 0) "${h}p MP4" else "MP4"
        callback(
            newExtractorLink("Nxsha", "$label · $qLabel", url, ExtractorLinkType.VIDEO) {
                this.referer = ref
                this.quality = qualityOf(h)
                this.headers = headers
            }
        )
        return 1
    }

    private fun extractDashSubtitles(
        mpdText: String,
        baseUrl: String,
        customHeaders: Map<String, String>,
        emittedSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val ua = currentUa()
        for (m in DASH_TEXT_AS_RE.findAll(mpdText)) {
            val attrs = m.groupValues[1]
            val body = m.groupValues[2]
            val rawUrl = BASE_URL_RE.find(body)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val abs = NxshaLocalProxy.resolveUrl(baseUrl, rawUrl.replace("&amp;", "&"))
            if (!SUB_EXT_RE.containsMatchIn(abs) || SUB_SKIP_RE.containsMatchIn(abs)) continue
            if (!emittedSubUrls.add(abs)) continue
            val langAttr = DASH_LANG_RE.find(attrs)?.groupValues?.getOrNull(1).orEmpty()
            val proxied = NxshaLocalProxy.registerSubtitle(abs, customHeaders, ua)
            safeEmitSub(subtitleCallback, webSubLabel(langAttr, abs), proxied)
        }
    }

    private fun extractHlsSubtitles(
        hlsText: String,
        baseUrl: String,
        customHeaders: Map<String, String>,
        emittedSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val ua = currentUa()
        for (m in HLS_SUB_LINE_RE.findAll(hlsText)) {
            val line = m.value
            val rawUri = ATTR_URI_RE.find(line)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val abs = NxshaLocalProxy.resolveUrl(baseUrl, rawUri)
            if (!emittedSubUrls.add(abs)) continue
            val name = ATTR_NAME_RE.find(line)?.groupValues?.getOrNull(1).orEmpty()
            val lang = ATTR_LANG_RE.find(line)?.groupValues?.getOrNull(1).orEmpty()
            val hint = listOf(name, lang).filter { it.isNotBlank() }.joinToString(" ")
            val lower = abs.substringBefore('#').substringBefore('?').lowercase()
            // Nếu URI là file .vtt/.srt trực tiếp thì proxy thẳng, bỏ qua playlist .m3u8 phụ đề
            if (lower.endsWith(".m3u8")) continue
            val proxied = NxshaLocalProxy.registerSubtitle(abs, customHeaders, ua)
            safeEmitSub(subtitleCallback, webSubLabel(hint, abs), proxied)
        }
    }

    private suspend fun emitDash(
        url: String,
        label: String,
        customHeaders: Map<String, String>,
        emittedSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val fetched = NxshaLocalProxy.fetchText(url, customHeaders, currentUa())
        if (fetched == null || !fetched.second.contains("<MPD", ignoreCase = true)) {
            NxshaLogger.w(TAG, "Bỏ qua DASH chết/bị chặn ($label): ${url.take(100)}")
            return 0
        }
        val (finalUrl, mpdText) = fetched
        extractDashSubtitles(mpdText, finalUrl, customHeaders, emittedSubUrls, subtitleCallback)
        val proxiedMpd = NxshaLocalProxy.registerDashManifest(mpdText, finalUrl, customHeaders, currentUa())
        val maxHeight = Regex("""height="(\d+)"""", RegexOption.IGNORE_CASE)
            .findAll(mpdText)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: 0
        val qLabel = if (maxHeight > 0) "${maxHeight}p DASH" else "DASH"

        // Dùng LocalProxy nên không truyền Referer/Headers trực tiếp cho ExoPlayer (proxy tự quản lý)
        callback(makeProxiedLink(label, qLabel, proxiedMpd, qualityOf(maxHeight), ExtractorLinkType.DASH))
        return 1
    }

    private suspend fun emitHls(
        url: String,
        label: String,
        customHeaders: Map<String, String>,
        emittedSubUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val fetched = NxshaLocalProxy.fetchText(url, customHeaders, currentUa())
        if (fetched == null || !fetched.second.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U")) {
            NxshaLogger.w(TAG, "Bỏ qua HLS chết/bị chặn ($label): ${url.take(100)}")
            return 0
        }
        val (finalUrl, rawText) = fetched
        val cleanText = rawText.trimStart('\uFEFF').replace("\r\n", "\n")
        extractHlsSubtitles(cleanText, finalUrl, customHeaders, emittedSubUrls, subtitleCallback)

        if (!cleanText.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val proxied = NxshaLocalProxy.registerPlaylist(cleanText, finalUrl, customHeaders, currentUa())
            val h = Regex("""(?:_v|_)(\d{3,4})p?(?:[._/?]|$)""", RegexOption.IGNORE_CASE)
                .find(finalUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.takeIf { it in 240..4320 }
                ?: parseHeightFromText(label)
            val qLabel = if (h > 0) "${h}p" else "HLS"
            callback(makeProxiedLink(label, qLabel, proxied, qualityOf(h), ExtractorLinkType.M3U8))
            return 1
        }

        val lines = cleanText.lines()
        val headerTags = mutableListOf<String>()
        val mediaLines = mutableListOf<String>()
        val variants = mutableListOf<HlsVariant>()
        val seenVarUrls = HashSet<String>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) -> {
                    val nextUri = lines.drop(i + 1)
                        .firstOrNull { it.isNotBlank() && !it.trimStart().startsWith("#") }
                        ?.trim()
                    if (nextUri != null) {
                        val absVar = NxshaLocalProxy.resolveUrl(finalUrl, nextUri)
                        if (seenVarUrls.add(absVar)) {
                            val res = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(line)
                            val h = res?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                            val bw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                                .find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                            variants.add(HlsVariant(line, absVar, h, bw))
                        }
                    }
                    while (i + 1 < lines.size && lines[i + 1].trim().startsWith("#")) i++
                    i++
                }
                line.startsWith("#EXT-X-MEDIA", ignoreCase = true) -> mediaLines.add(line)
                line.startsWith("#EXTM3U") ||
                    line.startsWith("#EXT-X-VERSION") ||
                    line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") -> headerTags.add(line)
            }
            i++
        }

        var emittedCount = 0
        val ua = currentUa()
        val sorted = variants.sortedWith(compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth })
        val port = NxshaLocalProxy.ensureStarted()

        if (sorted.size > 1 && port > 0) {
            val hdr = NxshaLocalProxy.sanitizeHeadersForUrl(finalUrl, customHeaders, ua)
            val rewrittenMedia = mediaLines.map { m ->
                NxshaLocalProxy.rewriteHlsUriLine(m, finalUrl, hdr, port)
            }
            for (v in sorted) {
                val proxiedVar = NxshaLocalProxy.registerRemotePlaylist(v.absUrl, customHeaders, ua)
                val singleMaster = buildString {
                    if (headerTags.none { it.startsWith("#EXTM3U") }) append("#EXTM3U\n")
                    headerTags.forEach { append(it).append('\n') }
                    rewrittenMedia.forEach { append(it).append('\n') }
                    append(v.infLine).append('\n')
                    append(proxiedVar).append('\n')
                }
                val singleUrl = NxshaLocalProxy.registerInlinePlaylist(singleMaster)
                val qLabel = if (v.height > 0) "${v.height}p" else "Stream"
                callback(makeProxiedLink(label, qLabel, singleUrl, qualityOf(v.height), ExtractorLinkType.M3U8))
                emittedCount++
            }
        }

        val fullMasterUrl = NxshaLocalProxy.registerPlaylist(cleanText, finalUrl, customHeaders, ua)
        val bestH = sorted.firstOrNull()?.height ?: 0
        callback(
            makeProxiedLink(
                label,
                if (sorted.size > 1) "Auto" else if (bestH > 0) "${bestH}p" else "HLS",
                fullMasterUrl,
                if (sorted.size > 1) Qualities.Unknown.value else qualityOf(bestH),
                ExtractorLinkType.M3U8
            )
        )
        return emittedCount + 1
    }

    private suspend fun makeProxiedLink(
        label: String,
        quality: String,
        url: String,
        qualityValue: Int,
        type: ExtractorLinkType
    ): ExtractorLink {
        return newExtractorLink("Nxsha", "$label · $quality", url, type) {
            this.referer = ""
            this.quality = qualityValue
            this.headers = emptyMap()
        }
    }

    private fun qualityOf(h: Int): Int = when {
        h >= 2000 -> Qualities.P2160.value
        h >= 1400 -> Qualities.P1440.value
        h >= 1000 -> Qualities.P1080.value
        h >= 700 -> Qualities.P720.value
        h >= 450 -> Qualities.P480.value
        h >= 340 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun webSubLabel(hint: String, url: String): String {
        val combined = "$hint $url".lowercase()
        return when {
            Regex("""(?:^|[/_\-.\s])(vi|vie|vietnamese|tiếng việt)(?:$|[/_\-.\s])""").containsMatchIn(combined) -> "Vietnamese"
            Regex("""(?:^|[/_\-.\s])(en|eng|english)(?:$|[/_\-.\s])""").containsMatchIn(combined) -> "English"
            hint.isNotBlank() -> hint.take(24).trim()
            else -> "Web"
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun sniffPage(pageUrl: String): Sniffed {
        val ctx = appContext ?: throw IllegalStateException("Chưa khởi tạo Context")
        val media = Collections.synchronizedSet(LinkedHashSet<String>())
        val subsMap = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val firstHit = CompletableDeferred<Unit>()
        val cfFlag = AtomicBoolean(false)
        val holder = AtomicReference<WebView?>(null)
        val siteHost = try { URI(NxshaConfig.SITE).host ?: "" } catch (_: Exception) { "" }
        val main = Handler(Looper.getMainLooper())

        fun recordSub(rawUrl: String, label: String = "") {
            val u = rawUrl.trim()
            if (!u.startsWith("http", ignoreCase = true) || SUB_SKIP_RE.containsMatchIn(u)) return
            synchronized(subsMap) {
                if (!subsMap.containsKey(u)) subsMap[u] = label.trim()
            }
        }

        val bridge = object {
            @JavascriptInterface
            fun onSub(url: String?, label: String?) {
                if (!url.isNullOrBlank()) recordSub(url, label.orEmpty())
            }

            @JavascriptInterface
            fun onMedia(url: String?) {
                val u = url?.trim().orEmpty()
                if (u.startsWith("http", ignoreCase = true) && MEDIA_EXT_RE.containsMatchIn(u)) {
                    if (media.add(u)) firstHit.complete(Unit)
                }
            }
        }

        main.post {
            try {
                val wv = WebView(ctx)
                holder.set(wv)
                val s = wv.settings
                s.javaScriptEnabled = true
                s.domStorageEnabled = true
                s.mediaPlaybackRequiresUserGesture = false
                s.loadsImagesAutomatically = false
                userAgent = s.userAgentString ?: userAgent

                val cookies = CookieManager.getInstance()
                cookies.setAcceptCookie(true)
                cookies.setAcceptThirdPartyCookies(wv, true)
                wv.addJavascriptInterface(bridge, "NxshaBridge")

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        val accept = request.requestHeaders?.entries
                            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
                            ?.value?.lowercase().orEmpty()
                        val isMediaUrl = MEDIA_EXT_RE.containsMatchIn(u) ||
                            accept.contains("mpegurl") ||
                            accept.contains("dash+xml")
                        if (isMediaUrl) {
                            if (media.add(u)) firstHit.complete(Unit)
                        } else if (SUB_EXT_RE.containsMatchIn(u)) {
                            recordSub(u)
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        main.postDelayed({
                            holder.get()?.evaluateJavascript(SNIFF_HELPER_JS, null)
                        }, 2_500L)
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        if (request == null) return false
                        val host = request.url?.host ?: return false
                        return request.isForMainFrame && siteHost.isNotBlank() && !host.endsWith(siteHost)
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        val code = errorResponse?.statusCode ?: return
                        if (request != null && request.isForMainFrame && (code == 403 || code == 503)) {
                            cfFlag.set(true)
                            NxshaLogger.w(TAG, "HTTP $code từ ${request.url}: có thể là Cloudflare")
                        }
                    }
                }
                wv.loadUrl(pageUrl, mapOf("Referer" to NxshaConfig.SITE + "/"))
            } catch (e: Exception) {
                NxshaLogger.e(TAG, "Không tạo được WebView", e)
                firstHit.complete(Unit)
            }
        }

        withTimeoutOrNull(NxshaConfig.SNIFF_TIMEOUT_MS) {
            firstHit.await()
            delay(NxshaConfig.SNIFF_GRACE_MS)
        }

        // Thu thập nốt thẻ <track> trước khi đóng WebView
        val domFlush = CompletableDeferred<Unit>()
        main.post {
            try {
                holder.get()?.evaluateJavascript(SNIFF_HELPER_JS) { domFlush.complete(Unit) }
                    ?: domFlush.complete(Unit)
            } catch (_: Exception) {
                domFlush.complete(Unit)
            }
        }
        withTimeoutOrNull(800L) { domFlush.await() }

        main.post {
            try {
                holder.get()?.apply {
                    stopLoading()
                    removeJavascriptInterface("NxshaBridge")
                    loadUrl("about:blank")
                    removeAllViews()
                    destroy()
                }
            } catch (e: Exception) {
                NxshaLogger.w(TAG, "Dọn WebView lỗi: ${e.message}")
            }
        }

        val subsList = synchronized(subsMap) { subsMap.entries.map { WebSub(it.key, it.value) } }
        return Sniffed(media.toSet(), subsList, cfFlag.get())
    }
}
