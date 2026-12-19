package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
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
    }

    private data class Sniffed(val media: Set<String>, val subs: Set<String>, val cloudflareHit: Boolean)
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
            }
        }

        val seen = HashSet<String>()
        var emitted = 0

        // Bước 1: API (nhanh, chạy song song các provider)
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
            val tag = buildSourceTag(src.provider, src.label)
            emitted += emitStream(src.url, tag, src.type, src.headers, callback)
        }
        NxshaLogger.i(TAG, "Sau bước API: $emitted link sống")

        // Bước 2: WebView sniff, chỉ chạy khi API không có link sống
        if (emitted == 0) {
            val sources = NxshaConfig.SERVERS.take(NxshaConfig.MAX_SERVERS).map { srv ->
                Source(srv, NxshaConfig.embedUrl(id, target.isTv, s, e, srv))
            } + Source("Watch", NxshaConfig.watchUrl(id, target.isTv, s, e))

            val seenSubs = HashSet<String>()
            for (src in sources) {
                val sniffed = try {
                    sniffPage(src.url)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    NxshaLogger.w(TAG, "Sniff ${src.label} lỗi: ${ex.message}")
                    continue
                }

                val webSubs = sniffed.subs.filter { seenSubs.add(it) }.take(NxshaConfig.MAX_WEB_SUBS)
                for (sub in webSubs) subtitleCallback(newSubtitleFile(webSubLabel(sub), sub))

                if (sniffed.media.isEmpty()) {
                    val cfNote = if (sniffed.cloudflareHit) " (có dấu hiệu Cloudflare)" else ""
                    NxshaLogger.w(TAG, "${src.label}: không bắt được m3u8/mpd$cfNote")
                    continue
                }
                for (m in sniffed.media) {
                    if (seen.add(m)) emitted += emitStream(m, src.label, "", emptyMap(), callback)
                }
            }
        }

        subsJob.await().forEach { subtitleCallback(it) }

        if (emitted == 0) {
            NxshaLogger.reportError(TAG, "Không lấy được link phát nào cho $data")
        }
        emitted > 0
    }

    private fun buildSourceTag(provider: String, label: String): String {
        val p = provider.replaceFirstChar { it.uppercase() }
        return if (label.isNotBlank()) "$p ($label)" else p
    }

    private fun currentUa(): String = userAgent.ifBlank { DEFAULT_UA }

    private suspend fun emitStream(
        url: String,
        label: String,
        hintType: String,
        customHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val isDash = hintType == "mpd" || url.substringBefore('?').endsWith(".mpd", ignoreCase = true) ||
            url.contains(".mpd?", ignoreCase = true)
        return if (isDash) {
            emitDash(url, label, customHeaders, callback)
        } else {
            emitHls(url, label, customHeaders, callback)
        }
    }

    private suspend fun emitDash(
        url: String,
        label: String,
        customHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val fetched = NxshaLocalProxy.fetchText(url, customHeaders, currentUa())
        if (fetched == null || !fetched.second.contains("<MPD", ignoreCase = true)) {
            NxshaLogger.w(TAG, "Bỏ qua DASH chết/bị chặn ($label): ${url.take(100)}")
            return 0
        }
        val (finalUrl, mpdText) = fetched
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
        callback: (ExtractorLink) -> Unit
    ): Int {
        val fetched = NxshaLocalProxy.fetchText(url, customHeaders, currentUa())
        if (fetched == null || !fetched.second.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U")) {
            NxshaLogger.w(TAG, "Bỏ qua HLS chết/bị chặn ($label): ${url.take(100)}")
            return 0
        }
        val (finalUrl, rawText) = fetched
        val cleanText = rawText.trimStart('\uFEFF').replace("\r\n", "\n")

        if (!cleanText.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val proxied = NxshaLocalProxy.registerPlaylist(cleanText, finalUrl, customHeaders, currentUa())
            val h = Regex("""(?:_v|_)(\d{3,4})p?(?:[._/?]|$)""", RegexOption.IGNORE_CASE)
                .find(finalUrl)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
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
        return newExtractorLink("Nxsha", "Nxsha · $label · $quality", url, type) {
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

    private fun webSubLabel(url: String): String {
        val l = url.lowercase()
        return when {
            Regex("[/_.\\-](vi|vie|vietnamese)[/_.\\-]").containsMatchIn(l) -> "Vietnamese"
            Regex("[/_.\\-](en|eng|english)[/_.\\-]").containsMatchIn(l) -> "English"
            else -> "Web"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffPage(pageUrl: String): Sniffed {
        val ctx = appContext ?: throw IllegalStateException("Chưa khởi tạo Context")
        val media = Collections.synchronizedSet(LinkedHashSet<String>())
        val subs = Collections.synchronizedSet(LinkedHashSet<String>())
        val firstHit = CompletableDeferred<Unit>()
        val cfFlag = AtomicBoolean(false)
        val holder = AtomicReference<WebView?>(null)
        val siteHost = try { URI(NxshaConfig.SITE).host ?: "" } catch (_: Exception) { "" }
        val main = Handler(Looper.getMainLooper())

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

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        val low = u.lowercase()
                        if (low.contains(".m3u8") || low.contains(".mpd")) {
                            if (media.add(u)) firstHit.complete(Unit)
                        } else if ((low.contains(".vtt") || low.contains(".srt")) && !low.contains("thumb")) {
                            subs.add(u)
                        }
                        return null
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        if (request == null) return false
                        val host = request.url?.host ?: return false
                        return request.isForMainFrame && !host.endsWith(siteHost)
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

        main.post {
            try {
                holder.get()?.apply {
                    stopLoading()
                    loadUrl("about:blank")
                    removeAllViews()
                    destroy()
                }
            } catch (e: Exception) {
                NxshaLogger.w(TAG, "Dọn WebView lỗi: ${e.message}")
            }
        }

        return Sniffed(media.toSet(), subs.toSet(), cfFlag.get())
    }
}
