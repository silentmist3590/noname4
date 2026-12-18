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
        const val EMBED_URL = "https://embed.vidrift.net/embed"
        
        const val WYZIE_API_KEY         = ""                              
        const val OPENSUBTITLES_API_KEY = "YOUR_KEY"   
        const val SUBDL_API_KEY         = "YOUR_KEY"           
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val parts = data.split(":")
            val type = parts.getOrNull(0) ?: "movie"
            val id = parts.getOrNull(1) ?: return@withContext false

            val embedUrl = if (type == "tv") {
                val s = parts.getOrNull(2) ?: "1"
                val e = parts.getOrNull(3) ?: "1"
                "$EMBED_URL/tv/$id/$s/$e"
            } else {
                "$EMBED_URL/movie/$id"
            }

            // 1. Tự động nạp phụ đề (02 Việt hoặc 02 Anh)
            loadSubtitles(id, subtitleCallback)

            // 2. Sniff link video và bóc tách đa chất lượng
            val videoUrl = interceptVideoUrl(embedUrl)
            if (!videoUrl.isNullOrBlank()) {
                try {
                    // Sử dụng streamUrl thay cho url để khớp với M3u8Helper SDK
                    M3u8Helper.generateM3u8(
                        source = "VidRift",
                        streamUrl = videoUrl, 
                        referer = "https://embed.vidrift.net/"
                    ).forEach { link ->
                        callback(link)
                    }
                } catch (e: Exception) {
                    // FIX: Sử dụng named arguments để tránh lỗi Argument type mismatch
                    callback(
                        newExtractorLink(
                            source = "VidRift",
                            name = "VidRift Server",
                            url = videoUrl,
                            referer = "https://embed.vidrift.net/",
                            type = ExtractorLinkType.VIDEO,
                            quality = Qualities.Unknown.value
                        )
                    )
                }
                return@withContext true
            }

            return@withContext false
        } catch (e: Exception) {
            return@withContext false
        }
    }

    private suspend fun loadSubtitles(id: String, callback: (SubtitleFile) -> Unit) {
        runCatching {
            val response = app.get("https://sub.wyzie.ru/search?id=$id").text
            val jsonArray = com.fasterxml.jackson.databind.ObjectMapper().readTree(response)
            val tempSubs = mutableListOf<SubtitleFile>()
            
            if (jsonArray.isArray) {
                for (node in jsonArray) {
                    val langCode = node.get("language")?.asText() ?: "en"
                    val subUrl = node.get("url")?.asText() ?: continue
                    val displayLang = if (langCode.contains("vi", true)) "Vietnamese" else "English"
                    tempSubs.add(SubtitleFile(displayLang, subUrl))
                }
            }

            val filtered = tempSubs.filter { it.lang == "Vietnamese" }.take(2).ifEmpty {
                tempSubs.filter { it.lang == "English" }.take(2)
            }
            filtered.forEach { callback(it) }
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
                        Handler(Looper.getMainLooper()).post {
                            try { wv.stopLoading(); wv.destroy() } catch (_: Exception) {}
                        }
                        if (!cont.isCompleted) cont.resume(res)
                    }
                }

                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                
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
