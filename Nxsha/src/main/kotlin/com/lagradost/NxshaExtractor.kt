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
            "Mozilla/5.0 (Linux; Android 7.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

        @Volatile
        var appContext: Context? = null

        @Volatile
        var userAgent: String = ""
    }

    private data class Sniffed(val media: Set<String>, val subs: Set<String>, val cloudflareHit: Boolean)
    private data class Source(val label: String, val url: String)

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

        NxshaSubtitles.fetch(id, target.isTv, s, e).forEach { subtitleCallback(it) }

        val seen = HashSet<String>()
        var emitted = 0

        // Bước 1: API (nhanh, không cần WebView)
        val apiLinks = try {
            NxshaApi.fetchMedia(id, target.isTv, s, e)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            NxshaLogger.w(TAG, "API lỗi: ${ex.message}")
            emptySet<String>()
        }
        for (url in apiLinks) {
            if (seen.add(url)) emitted += emitStream(url, "API", buildHeaders(), callback)
        }
        NxshaLogger.i(TAG, "Sau bước API: $emitted link")

        // Bước 2: WebView sniff, chỉ chạy khi API không có link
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
                    NxshaLogger.w(TAG, "${src.label}: không bắt được m3u8$cfNote")
                    continue
                }
                val headers = buildHeaders()
                for (m in sniffed.media) {
                    if (seen.add(m)) emitted += emitStream(m, src.label, headers, callback)
                }
            }
        }

        if (emitted == 0) {
            NxshaLogger.reportError(TAG, "Không lấy được link nào cho $data")
        }
        emitted > 0
    }

    private fun buildHeaders(): Map<String, String> {
        val h = mutableMapOf("User-Agent" to userAgent.ifBlank { DEFAULT_UA })
        val cookie = try {
            CookieManager.getInstance().getCookie(NxshaConfig.SITE)
        } catch (e: Exception) {
            null
        }
        if (!cookie.isNullOrBlank()) h["Cookie"] = cookie
        return h
    }

    private suspend fun emitStream(
        url: String,
        label: String,
        headers: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        if (url.contains(".mpd", ignoreCase = true)) {
            callback(makeLink(label, "DASH", url, Qualities.Unknown.value, headers, ExtractorLinkType.DASH))
            return 1
        }
        return emitHls(url, label, headers, callback)
    }

    private suspend fun emitHls(
        url: String,
        label: String,
        headers: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val text = try {
            app.get(url, headers = headers, referer = NxshaConfig.SITE + "/").text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.w(TAG, "Không đọc được playlist: ${e.message}")
            ""
        }

        val variants = parseVariants(url, text)
        if (variants.isEmpty()) {
            callback(makeLink(label, "Auto", url, Qualities.Unknown.value, headers, ExtractorLinkType.M3U8))
            return 1
        }
        for ((height, vUrl) in variants) {
            val q = if (height > 0) "${height}p" else "Auto"
            callback(makeLink(label, q, vUrl, qualityOf(height), headers, ExtractorLinkType.M3U8))
        }
        return variants.size
    }

    private suspend fun makeLink(
        label: String,
        quality: String,
        url: String,
        qualityValue: Int,
        headers: Map<String, String>,
        type: ExtractorLinkType
    ): ExtractorLink {
        return newExtractorLink("Nxsha", "Nxsha · $label · $quality", url, type) {
            this.referer = NxshaConfig.SITE + "/"
            this.quality = qualityValue
            this.headers = headers
        }
    }

    private fun qualityOf(h: Int): Int = when {
        h >= 1080 -> Qualities.P1080.value
        h >= 720 -> Qualities.P720.value
        h >= 480 -> Qualities.P480.value
        h >= 360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun parseVariants(base: String, text: String): List<Pair<Int, String>> {
        if (!text.contains("#EXT-X-STREAM-INF")) return emptyList()
        val lines = text.lines()
        val out = mutableListOf<Pair<Int, String>>()
        lines.forEachIndexed { i, raw ->
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-STREAM-INF")) return@forEachIndexed
            val next = lines.getOrNull(i + 1)?.trim().orEmpty()
            if (next.isEmpty() || next.startsWith("#")) return@forEachIndexed
            val h = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            out.add(h to resolveUrl(base, next))
        }
        return out.sortedByDescending { it.first }
    }

    private fun resolveUrl(base: String, rel: String): String = try {
        URI(base).resolve(rel).toString()
    } catch (e: Exception) {
        rel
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
        val siteHost = try { URI(NxshaConfig.SITE).host ?: "" } catch (e: Exception) { "" }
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
