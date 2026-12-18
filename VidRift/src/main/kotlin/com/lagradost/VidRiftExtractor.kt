package com.lagradost

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.*
import android.widget.Toast
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

class VidRiftExtractor {
    companion object {
        @Volatile var appContext: Context? = null
        const val EMBED_URL = "https://embed.vidrift.net/embed"
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/110.0.0.0 Safari/537.36"
    }

    suspend fun invoke(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val log = StringBuilder("VidRift Log: $data\n")
        try {
            val isTv = data.startsWith("tv:")
            val id = if (isTv) data.split(":")[1] else data.filter { it.isDigit() }
            val embedUrl = if (isTv) {
                val parts = data.split(":")
                "$EMBED_URL/tv/$id/${parts[2]}/${parts[3]}"
            } else {
                "$EMBED_URL/movie/$id"
            }

            // Nạp phụ đề ngoài (WyzieSub)
            nạpPhụĐề(id, isTv, subtitleCallback)

            // Sniff link video
            val videoUrl = interceptVideoUrl(embedUrl)
            if (!videoUrl.isNullOrBlank()) {
                callback(newExtractorLink("VidRift", "VidRift Server", videoUrl, null) {
                    this.referer = "https://embed.vidrift.net/"
                    this.quality = 1080
                })
                return@withContext true
            }

            // Fallback WebView
            callback(newExtractorLink("VidRift", "VidRift (Web)", embedUrl, null) {
                this.referer = "https://embed.vidrift.net/"
            })
            return@withContext true
        } catch (e: Exception) {
            log.append("Error: ${e.message}\n")
            copyToClipboard(log.toString())
            return@withContext false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun interceptVideoUrl(url: String): String? {
        val ctx = appContext ?: return null
        return suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val wv = WebView(ctx)
                val finished = AtomicBoolean(false)
                fun finish(res: String?) {
                    if (finished.compareAndSet(false, true)) {
                        wv.destroy()
                        if (!cont.isCompleted) cont.resume(res)
                    }
                }

                wv.settings.apply { javaScriptEnabled = true; domStorageEnabled = true }
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                        val msg = cm?.message() ?: ""
                        if (msg.startsWith("LINK:")) finish(msg.removePrefix("LINK:"))
                        return true
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView?, u: String?) {
                        v?.evaluateJavascript("(function(){ setInterval(function(){ var p=window.player||window.playerjs; if(p&&p.api) console.log('LINK:'+p.api('file')); }, 1000); })();", null)
                    }
                    override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? {
                        val u = r?.url?.toString() ?: ""
                        if (u.contains(".m3u8") || (u.contains(".mp4") && !u.contains("blank.mp4"))) finish(u)
                        return null
                    }
                }
                wv.loadUrl(url)
                Handler(Looper.getMainLooper()).postDelayed({ finish(null) }, 20000)
            }
        }
    }

    private suspend fun nạpPhụĐề(id: String, isTv: Boolean, callback: (SubtitleFile) -> Unit) {
        runCatching {
            // Tích hợp WyzieSub (miễn phí, không key)
            val subUrl = "https://sub.wyzie.ru/search?imdb_id=tt$id" // Giả sử ID là IMDB hoặc TMDB tương ứng
            // Logic parse phụ đề ở đây...
            // callback(SubtitleFile("Vietnamese", "url_sub", "vi"))
        }
    }

    private fun copyToClipboard(text: String) {
        val ctx = appContext ?: return
        Handler(Looper.getMainLooper()).post {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("vidrift_log", text))
            Toast.makeText(ctx, "Đã copy log lỗi", Toast.LENGTH_SHORT).show()
        }
    }
}
