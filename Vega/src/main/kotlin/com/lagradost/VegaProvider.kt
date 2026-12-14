package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

object CloudflareHelper {
    var appContext: Context? = null
    private var savedCookies: String? = null

    fun saveCookies(cookies: String) {
        savedCookies = cookies
    }

    fun getCookies(): String? = savedCookies

    fun headersOf(referer: String): Map<String, String> {
        return mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Referer" to referer,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,vi;q=0.8"
        ).let {
            if (!savedCookies.isNullOrBlank()) it + ("Cookie" to savedCookies!!) else it
        }
    }

    fun isBlockPage(html: String): Boolean {
        val h = html.take(4000)
        return h.contains("Attention Required", true) ||
                h.contains("Just a moment", true) ||
                h.contains("cf_chl", true) ||
                h.contains("Verify you are human", true) ||
                h.contains("Sorry, you have been blocked", true) ||
                h.contains("Enable JavaScript and cookies", true) ||
                h.contains("challenge-platform", true)
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun webViewFetch(url: String, referer: String): Document? {
        val ctx = appContext ?: CommonActivity.activity
        if (ctx == null) {
            android.util.Log.e("CloudflareHelper", "⚠️ No Context available for WebView fetch. App might be in background.")
            return null
        }
        
        return suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                var wv: WebView? = null
                val finished = AtomicBoolean(false)
                var probes = 0

                fun persist() {
                    runCatching {
                        val ck = CookieManager.getInstance().getCookie(url)
                        if (!ck.isNullOrBlank() && ck.contains("cf_clearance")) {
                            saveCookies(ck)
                        }
                        CookieManager.getInstance().flush()
                    }
                }

                fun finish(html: String?) {
                    if (!finished.compareAndSet(false, true)) return
                    persist()
                    handler.post {
                        runCatching {
                            wv?.let {
                                it.stopLoading()
                                (it.parent as? ViewGroup)?.removeView(it)
                                it.destroy()
                            }
                        }
                    }
                    if (!cont.isCompleted) cont.resume(if (html != null) Jsoup.parse(html, url) else null)
                }

                // ✅ TĂNG TIMEOUT LÊN 30 GIÂY CHO CÁC TRANG CHẬM
                val watchdog = Runnable { finish(null) }
                handler.postDelayed(watchdog, 30_000)

                try {
                    CookieManager.getInstance().setAcceptCookie(true)
                    wv = WebView(ctx).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            loadWithOverviewMode = true
                            useWideViewPort = true
                            mediaPlaybackRequiresUserGesture = false
                            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        }
                        runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) }
                    }
                    
                    runCatching {
                        (CommonActivity.activity)?.addContentView(wv, ViewGroup.LayoutParams(1, 1))
                    }

                    val probeJs = """(function(){
                        var t=document.title||'';
                        var b=document.body?(document.body.innerText||'').slice(0,300):'';
                        var n=document.body?document.body.children.length:0;
                        return t+'\u0001'+b+'\u0001'+n;
                    })()"""

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, u: String?) {
                            fun step() {
                                probes++
                                view?.evaluateJavascript(probeJs) { raw ->
                                    val s = raw?.trim()?.removeSurrounding("\"")?.replace("\\n", " ") ?: ""
                                    val parts = s.split('\u0001')
                                    val title = parts.getOrElse(0) { "" }
                                    val body = parts.getOrElse(1) { "" }
                                    val kids = parts.getOrElse(2) { "0" }.toIntOrNull() ?: 0

                                    val challenged = title.contains("moment", true) ||
                                            title.contains("Attention", true) ||
                                            body.contains("Verify you are human", true)

                                    when {
                                        finished.get() -> {}
                                        challenged && probes < 15 -> handler.postDelayed({ step() }, 2000)
                                        kids < 3 && probes < 15 -> handler.postDelayed({ step() }, 2000)
                                        else -> view.evaluateJavascript("document.documentElement.outerHTML") { out ->
                                            val html = out?.trim()?.removeSurrounding("\"")
                                                ?.replace("\\\"", "\"")?.replace("\\n", "\n")
                                            if (html.isNullOrBlank() || isBlockPage(html)) {
                                                if (probes < 15) handler.postDelayed({ step() }, 2000)
                                                else finish(null)
                                            } else finish(html)
                                        }
                                    }
                                }
                            }
                            handler.postDelayed({ step() }, 1500)
                        }

                        override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean {
                            val u = r?.url?.toString() ?: return false
                            return !u.contains("vegamovie", true) && !u.contains("cloudflare", true)
                        }
                    }
                    wv.loadUrl(url, headersOf(referer))
                } catch (e: Throwable) {
                    android.util.Log.e("CloudflareHelper", "WebView exception: ${e.message}")
                    finish(null)
                }
            }
        }
    }
}
