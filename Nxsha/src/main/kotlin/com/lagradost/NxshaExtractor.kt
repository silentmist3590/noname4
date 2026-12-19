package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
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

        // User-Agent của WebView. Cookie cf_clearance gắn với UA này nên phải dùng cùng UA khi tải.
        @Volatile
        var userAgent: String = ""
    }

    private data class Sniffed(val media: Set<String>, val subs: Set<String>, val cloudflareHit: Boolean)

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val parts = data.split(":")
        val isTv = parts[0] == "tv"
        val id = parts.getOrNull(1) ?: throw IllegalArgumentException("data không hợp lệ: $data")
        val season = parts.getOrNull(2)?.toIntOrNull()
        val episode = parts.getOrNull(3)?.toIntOrNull()
        NxshaLogger.i(TAG, "Bắt đầu lấy link: $data")

        // Phụ đề bên ngoài (Wyzie, OpenSubtitles, SubDL)
        NxshaSubtitles.fetch(id, isTv, season, episode).forEach { subtitleCallback(it) }

        val seenMedia = HashSet<String>()
        val seenSubs = HashSet<String>()
        var emitted = 0

        for (server in NxshaConfig.SERVERS.take(NxshaConfig.MAX_SERVERS)) {
            val embed = NxshaConfig.embedUrl(id, isTv, season, episode, server)
            val sniffed = try {
                sniffServer(embed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NxshaLogger.w(TAG, "Sniff $server lỗi: ${e.message}")
                continue
            }

            // Phụ đề của web
            val webSubs = sniffed.subs.filter { seenSubs.add(it) }.take(NxshaConfig.MAX_WEB_SUBS)
            for (sub in webSubs) {
                subtitleCallback(newSubtitleFile(webSubLabel(sub), sub))
            }

            if (sniffed.media.isEmpty()) {
                val cfNote = if (sniffed.cloudflareHit) " (có dấu hiệu Cloudflare)" else ""
                NxshaLogger.w(TAG, "$server: không bắt được m3u8$cfNote")
                continue
            }

            val headers = buildHeaders()
            for (m3u8 in sniffed.media) {
                if (seenMedia.add(m3u8)) {
                    emitted += emitHls(m3u8, server, headers, callback)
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

    private suspend fun emitHls(
        url: String,
        server: String,
        headers: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val referer = NxshaConfig.SITE + "/"
        val text = try {
            app.get(url, headers = headers, referer = referer).text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.w(TAG, "Không đọc được playlist $url: ${e.message}")
            ""
        }

        val variants = parseVariants(url, text)
        if (variants.isEmpty()) {
            callback(makeLink(server, "Auto", url, Qualities.Unknown.value, headers))
            return 1
        }
        for ((height, vUrl) in variants) {
            val label = if (height > 0) "${height}p" else "Auto"
            callback(makeLink(server, label, vUrl, qualityOf(height), headers))
        }
        return variants.size
    }

       private suspend fun makeLink(
        server: String,
        label: String,
        url: String,
        quality: Int,
        headers: Map<String, String>
    ): ExtractorLink {
        return newExtractorLink("Nxsha", "Nxsha · $server · $label", url, ExtractorLinkType.M3U8) {
            this.referer = NxshaConfig.SITE + "/"
            this.quality = quality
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
    private suspend fun sniffServer(embedUrl: String): Sniffed {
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
                s.loadsImagesAutomatically = false // tiết kiệm RAM và băng thông
                userAgent = s.userAgentString ?: userAgent

                val cookies = CookieManager.getInstance()
                cookies.setAcceptCookie(true)
                cookies.setAcceptThirdPartyCookies(wv, true)

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        val low = u.lowercase()
                        if (low.contains(".m3u8")) {
                            if (media.add(u)) firstHit.complete(Unit)
                        } else if ((low.contains(".vtt") || low.contains(".srt")) && !low.contains("thumb")) {
                            subs.add(u)
                        }
                        return null
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        // Chặn điều hướng khung chính sang domain lạ (quảng cáo, popup)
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
                            NxshaLogger.w(TAG, "HTTP $code từ ${request.url}: có thể là Cloudflare, WebView sẽ thử giải challenge")
                        }
                    }
                }
                wv.loadUrl(embedUrl, mapOf("Referer" to NxshaConfig.SITE + "/"))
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
