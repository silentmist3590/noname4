package com.lagradost

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.*
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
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
        
        // ── KHU VỰC ĐIỀN API KEY RIÊNG CHO TỪNG NGUỒN ──
        const val WYZIE_API_KEY         = ""                              // Wyzie Sub (Để trống nếu miễn phí)
        const val OPENSUBTITLES_API_KEY = "YOUR_OPENSUBTITLES_KEY_HERE"   // OpenSubtitles API Key
        const val SUBDL_API_KEY         = "YOUR_SUBDL_KEY_HERE"           // SubDL API Key
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val parts = data.split(":")
            val type = parts.getOrNull(0) ?: "movie"
            val id = parts.getOrNull(1) ?: data

            val embedUrl = if (type == "tv") {
                val season = parts.getOrNull(2) ?: "1"
                val episode = parts.getOrNull(3) ?: "1"
                "$EMBED_URL/tv/$id/$season/$episode"
            } else {
                "$EMBED_URL/movie/$id"
            }

            // 1. Thu thập phụ đề từ tất cả các nguồn
            val allSubtitles = mutableListOf<SubtitleFile>()
            fetchFromWyzie(id, allSubtitles)
            fetchFromOpenSubtitles(id, allSubtitles)
            fetchFromSubDL(id, allSubtitles)

            // 2. Lọc thông minh: Chỉ lấy 2 bản Vietsub, nếu không có lấy 2 bản English
            val vietnameseSubs = allSubtitles.filter { it.lang.equals("Vietnamese", true) }.take(2)
            val subtitlesToLoad = if (vietnameseSubs.isNotEmpty()) {
                vietnameseSubs
            } else {
                allSubtitles.filter { it.lang.equals("English", true) }.take(2)
            }

            // 3. Callback phụ đề vào player
            subtitlesToLoad.forEach { subtitleCallback(it) }

            // 4. Sniff link video (Bắt Master Playlist M3U8 để có đủ chất lượng)
            val videoUrl = interceptVideoUrl(embedUrl)
            if (!videoUrl.isNullOrBlank()) {
                callback(
                    newExtractorLink(
                        source = "VidRift",
                        name = "VidRift Server",
                        url = videoUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "https://embed.vidrift.net/"
                    }
                )
                return@withContext true
            }

            // 5. Fallback WebView nếu sniff thất bại
            callback(
                newExtractorLink(
                    source = "VidRift",
                    name = "VidRift (Web Fallback)",
                    url = embedUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://embed.vidrift.net/"
                }
            )
            return@withContext true
        } catch (e: Exception) {
            return@withContext false
        }
    }

    // ── Nguồn 1: Wyzie Sub ──────────────────────────────────────────────────
    private suspend fun fetchFromWyzie(id: String, list: MutableList<SubtitleFile>) {
        runCatching {
            val url = "https://sub.wyzie.ru/search?id=$id"
            val headers = if (WYZIE_API_KEY.isNotBlank()) mapOf("Authorization" to "Bearer $WYZIE_API_KEY") else emptyMap()
            
            val response = app.get(url, headers = headers).text
            val jsonArray = com.fasterxml.jackson.databind.ObjectMapper().readTree(response)
            
            if (jsonArray.isArray) {
                for (node in jsonArray) {
                    val langCode = node.get("language")?.asText() ?: "en"
                    val subUrl = node.get("url")?.asText() ?: continue
                    val displayLang = formatLanguage(langCode)
                    list.add(SubtitleFile(displayLang, subUrl))
                }
            }
        }
    }

    // ── Nguồn 2: OpenSubtitles (Dùng 'to' thay vì '=>') ──────────────────────
    private suspend fun fetchFromOpenSubtitles(id: String, list: MutableList<SubtitleFile>) {
        runCatching {
            if (OPENSUBTITLES_API_KEY == "YOUR_OPENSUBTITLES_KEY_HERE" || OPENSUBTITLES_API_KEY.isBlank()) return
            
            val url = "https://api.opensubtitles.com/api/v1/subtitles?tmdb_id=$id"
            val headers = mapOf(
                "Api-Key" to OPENSUBTITLES_API_KEY,
                "Content-Type" to "application/json",
                "User-Agent" to "CloudStream3"
            )
            
            val response = app.get(url, headers = headers).text
            val root = com.fasterxml.jackson.databind.ObjectMapper().readTree(response)
            val dataArray = root.get("data") ?: return

            if (dataArray.isArray) {
                for (item in dataArray) {
                    val attributes = item.get("attributes") ?: continue
                    val langCode = attributes.get("language")?.asText() ?: "en"
                    val files = attributes.get("files") ?: continue
                    val subUrl = files.get(0)?.get("file_url")?.asText() ?: continue
                    
                    list.add(SubtitleFile(formatLanguage(langCode), subUrl))
                }
            }
        }
    }

    // ── Nguồn 3: SubDL ──────────────────────────────────────────────────────
    private suspend fun fetchFromSubDL(id: String, list: MutableList<SubtitleFile>) {
        runCatching {
            if (SUBDL_API_KEY == "YOUR_SUBDL_KEY_HERE" || SUBDL_API_KEY.isBlank()) return
            
            val url = "https://api.subdl.com/api/v1/subtitles?api_key=$SUBDL_API_KEY&tmdb_id=$id"
            val response = app.get(url).text
            val root = com.fasterxml.jackson.databind.ObjectMapper().readTree(response)
            val subtitles = root.get("subtitles") ?: return

            if (subtitles.isArray) {
                for (sub in subtitles) {
                    val langCode = sub.get("language")?.asText() ?: "en"
                    val path = sub.get("url")?.asText() ?: continue
                    list.add(SubtitleFile(formatLanguage(langCode), "https://subdl.com$path"))
                }
            }
        }
    }

    private fun formatLanguage(langCode: String): String {
        return when (langCode.lowercase()) {
            "vi", "vietnamese", "viet" -> "Vietnamese"
            "en", "english" -> "English"
            else -> langCode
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
                        // Main Thread safety cho việc destroy WebView
                        Handler(Looper.getMainLooper()).post {
                            try {
                                wv.destroy()
                            } catch (_: Exception) {}
                        }
                        if (!cont.isCompleted) cont.resume(res)
                    }
                }

                wv.settings.apply { 
                    javaScriptEnabled = true 
                    domStorageEnabled = true 
                    loadsImagesAutomatically = false 
                }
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
}
