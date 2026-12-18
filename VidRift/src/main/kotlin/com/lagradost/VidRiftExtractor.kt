package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

class VidRiftExtractor {
    companion object {
        @Volatile var appContext: Context? = null
    }

    suspend fun invoke(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val parts = data.split(":")
        val type = parts.getOrNull(0) ?: "movie"
        val id = parts.getOrNull(1) ?: return@withContext false

        val embedUrl = if (type == "tv") {
            "https://embed.vidrift.net/embed/tv/$id/${parts.getOrNull(2) ?: "1"}/${parts.getOrNull(3) ?: "1"}"
        } else {
            "https://embed.vidrift.net/embed/movie/$id"
        }

        val videoUrl = interceptVideoUrl(embedUrl) ?: return@withContext false

        // Dùng M3u8Helper để tự bóc tách chất lượng (1080, 720,...) từ playlist Master
        M3u8Helper.generateM3u8(
            source = "VidRift",
            streamUrl = videoUrl,
            referer = "https://embed.vidrift.net/"
        ).forEach { callback(it) }
        
        return@withContext true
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
                        Handler(Looper.getMainLooper()).post { try { wv.destroy() } catch (_: Exception) {} }
                        if (!cont.isCompleted) cont.resume(res)
                    }
                }
                wv.settings.javaScriptEnabled = true
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView?, u: String?) {
                        v?.evaluateJavascript("(function(){ setInterval(function(){ var p=window.player||window.playerjs; if(p&&p.api) console.log('LINK:'+p.api('file')); }, 1000); })();", null)
                    }
                    override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? {
                        val u = r?.url?.toString() ?: ""
                        if (u.contains(".m3u8") && !u.contains("blank")) finish(u)
                        return null
                    }
                }
                wv.loadUrl(url)
                Handler(Looper.getMainLooper()).postDelayed({ finish(null) }, 25000)
            }
        }
    }
}
