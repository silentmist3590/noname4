package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class NxshaExtractor {
    companion object { var appContext: Context? = null }

    suspend fun invoke(data: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean = withContext(Dispatchers.IO) {
        try {
            val parts = data.split(":")
            val embedUrl = if (parts[0] == "tv") "https://nxsha.space/tv/${parts[1]}/${parts[2]}/${parts[3]}" else "https://nxsha.space/movie/${parts[1]}"
            
            // Load phụ đề
            NxshaSubtitles.getExternalSubs(parts[1], parts[0] == "tv", parts.getOrNull(2)?.toInt(), parts.getOrNull(3)?.toInt()).forEach { subtitleCallback(it) }

            // Sniff video
            val videoUrl = sniffVideo(embedUrl) ?: return@withContext false
            
            // Tách đa chất lượng chuẩn SDK
            M3u8Helper.generateM3u8("Nxsha", videoUrl, "https://nxsha.space/").forEach { callback(it) }
            true
        } catch (e: Exception) { false }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffVideo(url: String): String? {
        val ctx = appContext ?: return null
        return suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val wv = WebView(ctx)
                wv.settings.javaScriptEnabled = true
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? {
                        val u = r?.url?.toString() ?: ""
                        if (u.contains(".m3u8")) {
                            Handler(Looper.getMainLooper()).post { wv.destroy() }
                            if (!cont.isCompleted) cont.resume(u)
                        }
                        return null
                    }
                }
                wv.loadUrl(url)
            }
        }
    }
}
