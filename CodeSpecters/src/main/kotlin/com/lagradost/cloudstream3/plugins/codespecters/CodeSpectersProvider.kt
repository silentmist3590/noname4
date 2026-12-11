package com.lagradost.cloudstream3.plugins.codespecters

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private data class WebFetchResult(
    val status: Int,
    val contentType: String,
    val contentRange: String,
    val server: String,
    val bytes: ByteArray,
    val error: String? = null
)

private object WebViewStreamBridge {
    private class PendingFetch(
        val latch: CountDownLatch = CountDownLatch(1),
        val ref: AtomicReference<WebFetchResult?> = AtomicReference(null)
    )

    private val reqCounter = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, PendingFetch>()
    private val capturedUrls = Collections.synchronizedList(mutableListOf<String>())
    private val capturedDomIframes = Collections.synchronizedList(mutableListOf<String>())
    private val capturedSubtitles = Collections.synchronizedList(mutableListOf<String>())
    private val capturedApiResponses = ConcurrentHashMap<String, String>()
    fun getCapturedApiResponses(): Map<String, String> = HashMap(capturedApiResponses)
    private val capturedApiDiagnostics = Collections.synchronizedList(mutableListOf<String>())
    fun getCapturedApiDiagnostics(): List<String> =
        synchronized(capturedApiDiagnostics) { capturedApiDiagnostics.toList() }
    private fun safeApiLogUrl(raw: String): String =
        raw.substringBefore('?').substringBefore('#')
            .replace(Regex("/[A-Za-z0-9_-]{40,}"), "/<redacted-token>")
    private val capturedDebugNet = Collections.synchronizedList(mutableListOf<String>())
    private val capturedApiHeaders = ConcurrentHashMap<String, String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerPool = Executors.newCachedThreadPool()

    @Volatile
    private var activeWebView: WebView? = null

    @Volatile
    private var lastUserAgent: String = ""

    val lastButtons = mutableListOf<String>()

    fun getCapturedApiHeaders(): Map<String, String> = HashMap(capturedApiHeaders)
    fun getCapturedDomIframes(): List<String> = synchronized(capturedDomIframes) { capturedDomIframes.toList() }
    fun getCapturedSubtitles(): List<String> = synchronized(capturedSubtitles) { capturedSubtitles.toList() }
    fun getLastUserAgent(): String = lastUserAgent

    // Stop the hidden player completely after extraction so an iframe/ad cannot
    // continue playing audio behind CloudStream's native player.
    fun cleanup() {
        mainHandler.post {
            val wv = activeWebView
            activeWebView = null
            if (wv != null) {
                runCatching {
                    wv.evaluateJavascript(
                        "(window.__cs4WorkerInstances||[]).forEach(function(w){try{w.terminate();}catch(e){}});" +
                            "(window.__cs4WorkerBlobUrls||[]).forEach(function(u){try{URL.revokeObjectURL(u);}catch(e){}});",
                        null
                    )
                }
                runCatching { wv.stopLoading() }
                runCatching { wv.onPause() }
                runCatching { wv.loadUrl("about:blank") }
                runCatching {
                    (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                }
                runCatching { wv.removeAllViews() }
                runCatching { wv.destroy() }
            }
        }
    }

    private class JsBridge {
        @JavascriptInterface
        fun onOk(id: Long, status: Int, ct: String?, range: String?, srv: String?, b64: String?) {
            val rawBytes = runCatching {
                if (b64.isNullOrEmpty()) ByteArray(0) else Base64.decode(b64, Base64.DEFAULT)
            }.getOrDefault(ByteArray(0))
            pending.remove(id)?.let { pf ->
                pf.ref.set(
                    WebFetchResult(
                        status = status,
                        contentType = ct.orEmpty(),
                        contentRange = range.orEmpty(),
                        server = srv.orEmpty(),
                        bytes = rawBytes
                    )
                )
                pf.latch.countDown()
            }
        }

        @JavascriptInterface
        fun onErr(id: Long, err: String?) {
            pending.remove(id)?.let { pf ->
                pf.ref.set(
                    WebFetchResult(
                        status = -1,
                        contentType = "",
                        contentRange = "",
                        server = "",
                        bytes = ByteArray(0),
                        error = err ?: "JS fetch failed"
                    )
                )
                pf.latch.countDown()
            }
        }
                @JavascriptInterface
        fun onApiResponse(url: String?, body: String?, status: Int, contentType: String?) {
            if (url.isNullOrBlank()) return
            val responseBody = body.orEmpty()
            val safeUrl = safeApiLogUrl(url)
            if (capturedApiDiagnostics.size < 80) {
                capturedApiDiagnostics.add(
                    "JS response: HTTP $status ct=${contentType.orEmpty()} len=${responseBody.length} url=$safeUrl"
                )
            }
            if (capturedApiResponses.size >= 30) return
            val shouldCapture = url.contains("/api/", true) ||
                url.contains("sources", true) ||
                url.contains("resolve.php", true) ||
                url.contains("stream", true) ||
                responseBody.contains(".m3u8", true) ||
                responseBody.contains(".mp4", true) ||
                responseBody.contains("stream_url", true) ||
                responseBody.contains("\"sources\"", true) ||
                responseBody.contains("\"url\"", true)
            if (shouldCapture) {
                val maxLen = minOf(responseBody.length, 200_000)
                capturedApiResponses[url] = responseBody.substring(0, maxLen)
                Log.d("CS4ApiHook", "Captured API response: $safeUrl status=$status ct=${contentType.orEmpty()} len=${responseBody.length}")
            }
        }

        @JavascriptInterface
        fun onWorkerCreated(url: String?, workerType: String?) {
            if (url.isNullOrBlank()) return
            if (capturedApiDiagnostics.size < 80) {
                capturedApiDiagnostics.add(
                    "Worker created: type=${workerType.orEmpty()} url=${safeApiLogUrl(url)}"
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun prepare(
        context: Context,
        embedUrl: String,
        trace: StringBuilder,
        blockedHosts: Set<String> = emptySet<String>(),
        pageReferer: String = ""
    ): List<String> =
        suspendCoroutine { cont ->
            workerPool.execute {
                runCatching {
                    capturedUrls.clear()
                    capturedDomIframes.clear()
                    capturedSubtitles.clear()
                    capturedApiResponses.clear()
                    capturedApiDiagnostics.clear()
                    capturedDebugNet.clear()
                    capturedApiHeaders.clear()
                    lastButtons.clear()
                    lastUserAgent = ""
                    val pageLatch = CountDownLatch(1)
                    fun isNoisyAdUrl(u: String): Boolean =
                        u.contains("palledanswer", true) ||
                        u.contains("profitablecpmratenetwork", true) ||
                        u.contains("flushpersist", true) ||
                        u.contains("realizationnewestfangs", true) ||
                        u.contains("workdeadlinededicate", true) ||
                        u.contains("protrafficinspector", true) ||
                        u.contains("portalfluently", true) ||
                        u.contains("tynt.com", true) ||
                        u.contains("dtscout.com", true) ||
                        u.contains("dtscdn.com", true) ||
                        u.contains("onaudience.com", true) ||
                        u.contains("newshinyd.com", true) ||
                        u.contains("ozlinedsp.com", true) ||
                        u.contains("mrktmtrcs.net", true) ||
                        u.contains("histats.com", true) ||
                        (!embedUrl.contains("codespecters", true) && (
                            u.contains("doubleclick", true) ||
                            u.contains("googlesyndication", true) ||
                            u.contains("cloudflareinsights", true)
                        ))

                    mainHandler.post {
                        runCatching {
                            activeWebView?.stopLoading()
                            activeWebView?.destroy()
                        }
                        val wv = WebView(context.applicationContext)
                        wv.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            mediaPlaybackRequiresUserGesture = false
                            setSupportMultipleWindows(false)
                            javaScriptCanOpenWindowsAutomatically = false
                        }
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
                        )
                        wv.layout(0, 0, 1080, 1920)
                        wv.onResume()
                        wv.resumeTimers()
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                        wv.addJavascriptInterface(JsBridge(), "CS4WVBridge")
                        wv.webChromeClient = object : WebChromeClient() {
                            override fun onCreateWindow(
                                view: WebView?,
                                isDialog: Boolean,
                                isUserGesture: Boolean,
                                resultMsg: Message?
                            ): Boolean = false
                        }
                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val u = request?.url?.toString().orEmpty()
                                if (u.isBlank() ||
                                    u.startsWith("about:", true) ||
                                    u.startsWith("intent:", true) ||
                                    u.startsWith("market:", true)
                                ) {
                                    return true
                                }
                                if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
                                    return true
                                }
                                return isNoisyAdUrl(u)
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val u = request?.url?.toString().orEmpty()
                                val reqMethod = request?.method.orEmpty()
                                val reqHost = request?.url?.host?.lowercase().orEmpty()
                                val cleanU = u.substringBefore('?').substringBefore('#').lowercase()
                                if (isNoisyAdUrl(u)) {
                                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                val isBlockedHost = blockedHosts.any { bh ->
                                    reqHost == bh || reqHost.endsWith(".$bh") || u.contains(bh, ignoreCase = true)
                                }
                                val isStaticAsset = cleanU.endsWith(".css") || cleanU.endsWith(".png") ||
                                    cleanU.endsWith(".jpg") || cleanU.endsWith(".jpeg") ||
                                    cleanU.endsWith(".webp") || cleanU.endsWith(".svg") ||
                                    cleanU.endsWith(".gif") || cleanU.endsWith(".ico") ||
                                    cleanU.endsWith(".woff") || cleanU.endsWith(".woff2") ||
                                    cleanU.endsWith(".ttf")
                                val isTracker = u.contains("histats.com", true) ||
                                    u.contains("fonts.googleapis", true) ||
                                    u.contains("fonts.gstatic", true) ||
                                    u.contains("image.tmdb.org", true)
                                if (u.startsWith("http") && !isStaticAsset && !isTracker) {
                                    val netLabel = if (reqMethod.equals("POST", true)) "POST:$u" else u
                                    synchronized(capturedDebugNet) {
                                        if (capturedDebugNet.size < 40 && !capturedDebugNet.contains(netLabel)) {
                                            capturedDebugNet.add(netLabel)
                                        }
                                    }
                                }
                                val isSub = cleanU.endsWith(".vtt") || cleanU.endsWith(".srt") ||
                                    cleanU.endsWith(".ass") || cleanU.endsWith(".ssa") ||
                                    u.contains("/vtt/", true) || u.contains("/subtitle/", true) || u.contains("/msubt/", true)
                                if (isSub && u.startsWith("http")) {
                                    synchronized(capturedSubtitles) {
                                        if (!capturedSubtitles.contains(u)) capturedSubtitles.add(u)
                                    }
                                }
                                val isMediaOrApi = !isSub && !isStaticAsset && u.startsWith("http") &&
                                    (u.contains("/api/", true) ||
                                        u.contains("/ajax/", true) ||
                                        Regex("\\.(m3u8|mp4|mpd|mkv|webm)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u) ||
                                        u.contains("dash-mpd", true) ||
                                        u.contains("nextclickcdn", true) ||
                                        u.contains("tropascdn", true) ||
                                        u.contains("hakunaymatata", true) ||
                                        u.contains("workers.dev", true) ||
                                        u.contains("playlist", true) ||
                                        u.contains("manifest", true) ||
                                        u.contains("/hls/", true) ||
                                        u.contains("/m3u8", true) ||
                                        u.contains("/stream", true) ||
                                        u.contains("/sources", true) ||
                                        u.contains("/source/", true))
                                if (isMediaOrApi) {
                                    synchronized(capturedUrls) {
                                        if (!capturedUrls.contains(u)) capturedUrls.add(u)
                                    }
                                    val safeRequestUrl = safeApiLogUrl(u)
                                    val requestHeaderNames = request?.requestHeaders?.keys
                                        ?.sorted()?.joinToString(",").orEmpty()
                                    if (capturedApiDiagnostics.size < 80) {
                                        capturedApiDiagnostics.add(
                                            "WebView request: $reqMethod $safeRequestUrl headerNames=[$requestHeaderNames]"
                                        )
                                    }
                                    request?.requestHeaders?.forEach { (k, v) ->
                                        if (v.isNotBlank() &&
                                            (k.equals("x-player-key", true) ||
                                                k.startsWith("x-", true) ||
                                                k.equals("authorization", true) ||
                                                k.equals("referer", true) ||
                                                k.equals("origin", true))
                                        ) {
                                            capturedApiHeaders[k] = v
                                        }
                                    }
                                }
                                if (isBlockedHost) {
                                    return WebResourceResponse(
                                        "text/plain",
                                        "utf-8",
                                        403,
                                        "Forbidden",
                                        mapOf("Access-Control-Allow-Origin" to "*"),
                                        ByteArrayInputStream("Forbidden".toByteArray())
                                    )
                                }
                                if (Regex("\\.(ts|m4s|aac)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
                                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                return null
                            }
                                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                val hookJs = "(function(){" +
                                    "if(window.__csApiHook)return;window.__csApiHook=true;" +
                                    // Hook fetch
                                    "var oF=window.fetch;if(oF){window.fetch=function(){" +
                                    "var u=(arguments[0]&&arguments[0].url)||arguments[0]||'';" +
                                    "return oF.apply(this,arguments).then(function(r){" +
                                    "try{if(typeof u==='string'&&(u.indexOf('/api/')!==-1||u.indexOf('sources')!==-1||u.indexOf('stream')!==-1||u.indexOf('resolve.php')!==-1)){r.clone().text().then(function(t){try{window.CS4WVBridge.onApiResponse(u,t,r.status,r.headers.get('content-type')||'');}catch(e){}}).catch(function(){});}}catch(e){}" +
                                    "return r;});};}" +
                                    // Hook XHR
                                    "var oX=XMLHttpRequest.prototype.open;" +
                                    "XMLHttpRequest.prototype.open=function(m,u){" +
                                    "var s=this;this.addEventListener('load',function(){" +
                                    "try{if(typeof u==='string'&&(u.indexOf('/api/')!==-1||u.indexOf('sources')!==-1||u.indexOf('stream')!==-1||u.indexOf('resolve.php')!==-1)){var t='';try{if(s.responseType===''||s.responseType==='text')t=s.responseText||'';}catch(e){}window.CS4WVBridge.onApiResponse(u,t,s.status,s.getResponseHeader('content-type')||'');}}catch(e){}" +
                                    "});return oX.apply(this,arguments);};" +
                                    // Mute and pause all media in the hidden embed WebView.
                                    "var __cs4SilenceMedia=function(){try{document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();m.muted=true;m.volume=0;m.autoplay=false;}catch(e){}});}catch(e){}};" +
                                    "window.__cs4SilenceMedia=__cs4SilenceMedia;__cs4SilenceMedia();" +
                                    "try{if(!window.__cs4MediaMuteInstalled){window.__cs4MediaMuteInstalled=true;" +
                                    "var __cs4MediaProto=window.HTMLMediaElement&&HTMLMediaElement.prototype;" +
                                    "if(__cs4MediaProto&&!__cs4MediaProto.__cs4MuteWrapped){var __cs4OriginalPlay=__cs4MediaProto.play;" +
                                    "__cs4MediaProto.play=function(){try{this.muted=true;this.volume=0;}catch(e){}return __cs4OriginalPlay.apply(this,arguments);};" +
                                    "__cs4MediaProto.__cs4MuteWrapped=true;}" +
                                    "if(window.MutationObserver&&document.documentElement){new MutationObserver(__cs4SilenceMedia).observe(document.documentElement,{childList:true,subtree:true});}" +
                                    "}}catch(e){}" +
                                    // Observe workers to identify requests that bypass the main-window fetch/XHR hooks.
                                    "try{var NativeWorker=window.Worker;if(NativeWorker&&!NativeWorker.__cs4Wrapped){var WrappedWorker=function(u,o){" +
                                    "var workerUrl=String(u),opts=o||{},launchUrl=workerUrl,bridge=false;" +
                                    "if(workerUrl.indexOf('blob:')===0&&(!opts.type||opts.type==='classic')){try{" +
                                    "var prelude=" +
                                    JSONObject.quote(
                                        "var __cs4Emit=function(url,status,ct,body){try{if(typeof url==='string'&&(url.indexOf('/api/')!==-1||url.indexOf('sources')!==-1||url.indexOf('resolve.php')!==-1||url.indexOf('stream')!==-1)){self.postMessage({__cs4WorkerApiCapture:1,url:url,status:status||0,contentType:ct||'',body:String(body||'').slice(0,200000)});}}catch(e){}};" +
                                        "var __cs4NativeFetch=self.fetch;if(__cs4NativeFetch&&!self.__cs4FetchWrapped){self.fetch=function(){var a=arguments[0],u=(a&&a.url)||a||'';try{u=String(u);}catch(e){u='';}return __cs4NativeFetch.apply(this,arguments).then(function(r){try{var ct=r.headers&&r.headers.get?r.headers.get('content-type')||'':'';r.clone().text().then(function(t){__cs4Emit(u,r.status,ct,t);}).catch(function(){});}catch(e){}return r;});};self.__cs4FetchWrapped=true;}" +
                                        "try{var __cs4Open=XMLHttpRequest.prototype.open,__cs4Send=XMLHttpRequest.prototype.send;XMLHttpRequest.prototype.open=function(m,u){this.__cs4Url=String(u||'');return __cs4Open.apply(this,arguments);};XMLHttpRequest.prototype.send=function(){var x=this;x.addEventListener('load',function(){try{var t='';if(x.responseType===''||x.responseType==='text')t=x.responseText||'';else if(x.responseType==='json'&&x.response)t=JSON.stringify(x.response);var ct=x.getResponseHeader('content-type')||'';__cs4Emit(x.__cs4Url,x.status,ct,t);}catch(e){}},{once:true});return __cs4Send.apply(this,arguments);};}catch(e){}"
                                    ) +
                                    ";" +
                                    "var source=null;try{var sx=new XMLHttpRequest();sx.open('GET',workerUrl,false);sx.send(null);if((sx.status===0||sx.status===200)&&typeof sx.responseText==='string'&&sx.responseText.length>0&&sx.responseText.length<800000)source=sx.responseText;}catch(e){}" +
                                    "var wrapped=prelude+(source!==null?'\\n'+source:'\\nimportScripts('+JSON.stringify(workerUrl)+');');" +
                                    "var proxyUrl=URL.createObjectURL(new Blob([wrapped],{type:'application/javascript'}));launchUrl=proxyUrl;bridge=true;" +
                                    "window.__cs4WorkerBlobUrls=window.__cs4WorkerBlobUrls||[];window.__cs4WorkerBlobUrls.push(proxyUrl);" +
                                    "}catch(e){try{window.CS4WVBridge.onWorkerCreated(workerUrl,'classic+capture-setup-failed:'+String(e));}catch(_e){}}}" +
                                    "var worker=new NativeWorker(launchUrl,o);" +
                                    "if(bridge){worker.addEventListener('message',function(ev){var d=ev&&ev.data;if(d&&d.__cs4WorkerApiCapture===1){try{ev.stopImmediatePropagation();}catch(e){}try{window.CS4WVBridge.onApiResponse(d.url,d.body,d.status,d.contentType);}catch(e){}}},true);window.__cs4WorkerInstances=window.__cs4WorkerInstances||[];window.__cs4WorkerInstances.push(worker);}" +
                                    "try{window.CS4WVBridge.onWorkerCreated(workerUrl,bridge?'classic+response-capture':'classic+capture-unavailable');}catch(e){}return worker;};" +
                                    "WrappedWorker.prototype=NativeWorker.prototype;try{Object.setPrototypeOf(WrappedWorker,NativeWorker);}catch(e){}WrappedWorker.__cs4Wrapped=true;window.Worker=WrappedWorker;}}catch(e){}" +
                                    "})();"
                                try { view?.evaluateJavascript(hookJs, null) } catch (_: Throwable) {}
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                try {
                                    view?.evaluateJavascript("window.__cs4SilenceMedia&&window.__cs4SilenceMedia();", null)
                                } catch (_: Throwable) {}
                                pageLatch.countDown()
                            }
                        }
                        activeWebView = wv
                        if (pageReferer.isNotBlank()) {
                            wv.loadUrl(embedUrl, mapOf("Referer" to pageReferer))
                        } else {
                            wv.loadUrl(embedUrl)
                        }
                    }

                    pageLatch.await(6_500L, TimeUnit.MILLISECONDS)

                    // Chờ tối đa ~18s nếu gặp Cloudflare/Turnstile challenge, bình thường ~10.8s
                    var infoObj: JSONObject? = null
                    var lastTitle = ""
                    var lastLoc = ""
                    var lastViewport = ""
                    var lastFormHtml = ""
                    var lastJsErrors = ""
                    var clickAttempts = 0
                    var lastClickAttempt = -10
                    var maxAttempts = 18
                    var attempt = 0
                    while (attempt < maxAttempts) {
                        Thread.sleep(600L)
                        val infoLatch = CountDownLatch(1)
                        val infoRef = AtomicReference("")
                        val canClickNow = clickAttempts < 3 && (attempt - lastClickAttempt) >= 2 &&
                            synchronized(capturedDomIframes) { capturedDomIframes.isEmpty() } &&
                            synchronized(capturedUrls) {
                                capturedUrls.none { u ->
                                    val cu = u.substringBefore('?').lowercase()
                                    cu.endsWith(".m3u8") || cu.endsWith(".mp4") || cu.endsWith(".mpd")
                                }
                            }
                        mainHandler.post {
                            val wv = activeWebView
                            if (wv == null) {
                                infoLatch.countDown()
                            } else {
                                val tryClickFlag = if (canClickNow) "true" else "false"
                                val js = "(function(){try{" +
                                    "if(!window.__cs4ErrHook){window.__cs4ErrHook=true;window.__cs4Errs=[];window.addEventListener('error',function(e){window.__cs4Errs.push((e.message||'')+'@'+(e.lineno||0));});}" +
                                    "var clicked=false;var tapX=-1;var tapY=-1;" +
                                    "var ttl=(document.title||'').toLowerCase();" +
                                    "var cfBusy=ttl.indexOf('just a moment')!==-1||ttl.indexOf('attention required')!==-1||ttl.indexOf('checking your browser')!==-1;" +
                                    "var shownAlready=!!document.querySelector('.player-welcome-container.fading,.welcome-spinner.on');" +
                                    "if($tryClickFlag&&!cfBusy&&!shownAlready){" +
                                    "try{window.open=function(){return null;};}catch(_){}" +
                                    "var allB=Array.from(document.querySelectorAll('button,[role=button],a.btn,a[class*=btn]'));" +
                                    "var disB=allB.find(function(x){var t=(x.innerText||x.textContent||'').toLowerCase();return (t.indexOf('disabled')!==-1||t.indexOf('continue')!==-1||t.indexOf('proceed')!==-1||t.indexOf('i have')!==-1)&&t.indexOf('reload')===-1;});" +
                                    "if(disB){try{disB.click();}catch(_){}try{disB.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,view:window}));}catch(_){}clicked=true;}" +
                                    "var pbs=Array.from(document.querySelectorAll('.player-play-button,.play-button,#play,.play,[class*=play-btn],[class*=playBtn],button[aria-label*=play i],.vjs-big-play-button,.plyr__control--overlaid,video'));" +
                                    "pbs.forEach(function(pb){clicked=true;var r=pb.getBoundingClientRect();if(tapX<0&&r&&r.width>0&&r.height>0){tapX=r.left+r.width/2;tapY=r.top+r.height/2;}try{if(typeof pb.click==='function')pb.click();}catch(_){}try{pb.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,view:window}));}catch(_){}});" +
                                    "}" +
                                    "var vids=Array.from(document.querySelectorAll('video,source')).map(function(v){return v.currentSrc||v.src||'';}).filter(Boolean);" +
                                    "var ifrs=Array.from(document.querySelectorAll('iframe')).map(function(f){return f.src||f.getAttribute('data-src')||'';}).filter(Boolean);" +
                                    "var scrs=Array.from(document.querySelectorAll('script[src]')).map(function(s){return s.src||'';}).filter(Boolean);" +
                                    "var btns=Array.from(document.querySelectorAll('button,[role=button],[data-server],[data-id],[class*=server],[class*=play],select option')).map(function(b){return (b.innerText||b.textContent||b.getAttribute('aria-label')||b.id||b.getAttribute('class')||'').toString().trim();}).filter(function(s){return s.length>0&&s.length<45;});" +
                                    "var res=(window.performance&&performance.getEntriesByType)?performance.getEntriesByType('resource').map(function(e){return e.name;}):[];" +
                                    "var fEl=document.getElementById('welcome-play-form');" +
                                    "var formHtml=fEl?(fEl.outerHTML||'').replace(/\\s+/g,' ').slice(0,1400):'';" +
                                    "var hasTs=!!document.getElementById('cf-turnstile-widget')||!!document.querySelector('iframe[src*=\"challenges.cloudflare\"]');" +
                                    "return JSON.stringify({ua:navigator.userAgent||'',loc:location.href||'',vp:(window.innerWidth||0)+'x'+(window.innerHeight||0),title:document.title||'',clicked:clicked,shown:shownAlready,tapX:tapX,tapY:tapY,hasTs:hasTs,vids:vids,ifrs:ifrs.slice(0,10),scrs:scrs.slice(0,10),btns:btns.slice(0,12),res:res.slice(0,30),form:formHtml,errs:(window.__cs4Errs||[]).slice(0,5)});}catch(e){return '';}})();"
                                wv.evaluateJavascript(js) { raw ->
                                    infoRef.set(raw.orEmpty())
                                    infoLatch.countDown()
                                }
                            }
                        }
                        infoLatch.await(1_800L, TimeUnit.MILLISECONDS)
                        val rawInfo = infoRef.get().orEmpty()
                        if (rawInfo.isNotBlank() && rawInfo != "null" && rawInfo != "\"\"") {
                            runCatching {
                                val unquoted = if (rawInfo.startsWith("\"")) JSONObject("{\"v\":$rawInfo}").getString("v") else rawInfo
                                val parsed = JSONObject(unquoted)
                                infoObj = parsed
                                val uaVal = parsed.optString("ua")
                                if (uaVal.isNotBlank()) lastUserAgent = uaVal
                                val locVal = parsed.optString("loc")
                                if (locVal.isNotBlank()) lastLoc = locVal
                                val vpVal = parsed.optString("vp")
                                if (vpVal.isNotBlank()) lastViewport = vpVal
                                val fVal = parsed.optString("form")
                                if (fVal.isNotBlank()) lastFormHtml = fVal
                                parsed.optJSONArray("errs")?.let { arr ->
                                    if (arr.length() > 0) {
                                        lastJsErrors = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.joinToString(" | ")
                                    }
                                }
                                if (parsed.optBoolean("clicked", false)) {
                                    clickAttempts++
                                    lastClickAttempt = attempt
                                    val tapX = parsed.optDouble("tapX", -1.0)
                                    val tapY = parsed.optDouble("tapY", -1.0)
                                    if (tapX > 0.0 && tapY > 0.0) {
                                        mainHandler.post {
                                            val wv = activeWebView ?: return@post
                                            val density = wv.resources.displayMetrics.density.coerceAtLeast(1f)
                                            val px = (tapX.toFloat() * density).coerceIn(2f, 1078f)
                                            val py = (tapY.toFloat() * density).coerceIn(2f, 1918f)
                                            val downTime = SystemClock.uptimeMillis()
                                            val evDown = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
                                            val evUp = MotionEvent.obtain(downTime, downTime + 35L, MotionEvent.ACTION_UP, px, py, 0)
                                            wv.dispatchTouchEvent(evDown)
                                            wv.dispatchTouchEvent(evUp)
                                            evDown.recycle()
                                            evUp.recycle()
                                        }
                                    }
                                }
                                val t = parsed.optString("title")
                                if (t.isNotBlank()) {
                                    lastTitle = t
                                    if (t.contains("Just a moment", true) ||
                                        t.contains("Attention Required", true) ||
                                        t.contains("Checking your browser", true) ||
                                        parsed.optBoolean("hasTs", false)
                                    ) {
                                        maxAttempts = 30
                                    }
                                }
                                val ifrsArr = parsed.optJSONArray("ifrs")
                                if (ifrsArr != null) {
                                    synchronized(capturedDomIframes) {
                                        for (i in 0 until ifrsArr.length()) {
                                            val f = ifrsArr.optString(i)
                                            if (f.startsWith("http") && !capturedDomIframes.contains(f)) capturedDomIframes.add(f)
                                        }
                                    }
                                }
                                val vidsArr = parsed.optJSONArray("vids")
                                if (vidsArr != null) {
                                    synchronized(capturedUrls) {
                                        for (i in 0 until vidsArr.length()) {
                                            val v = vidsArr.optString(i)
                                            if (v.startsWith("http") && !capturedUrls.contains(v)) capturedUrls.add(v)
                                        }
                                    }
                                }
                                val resArr = parsed.optJSONArray("res")
                                if (resArr != null) {
                                    synchronized(capturedUrls) {
                                        for (i in 0 until resArr.length()) {
                                            val r = resArr.optString(i)
                                            if (r.startsWith("http") && !isNoisyAdUrl(r)) {
                                                if (!capturedUrls.contains(r)) capturedUrls.add(r)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val hasNonBlockedVideo = synchronized(capturedUrls) {
                            capturedUrls.any { u ->
                                val cu = u.substringBefore('?').lowercase()
                                val isBlocked = blockedHosts.any { bh -> u.contains(bh, ignoreCase = true) }
                                !isBlocked &&
                                    !u.contains("tropascdn", true) &&
                                    !cu.endsWith(".vtt") && !cu.endsWith(".srt") &&
                                    (cu.endsWith(".m3u8") || cu.endsWith(".mp4") || cu.endsWith(".mpd") ||
                                         cu.endsWith(".txt") || cu.endsWith(".php") ||
                                         u.contains("workers.dev", true) ||
                                         u.contains("hakunaymatata", true) ||
                                         u.contains("dash-mpd", true) ||
                                         u.contains("nextclickcdn", true))
                                   }
                            }
                        if (hasNonBlockedVideo) break
                        attempt++
                    }

                    val domIframesNow = synchronized(capturedDomIframes) { capturedDomIframes.toList() }
                    val hasAnyStreamYet = synchronized(capturedUrls) {
                        capturedUrls.any { u ->
                            val cu = u.substringBefore('?').lowercase()
                            cu.endsWith(".m3u8") || cu.endsWith(".mp4") || cu.endsWith(".mpd") ||
                                u.contains("hakunaymatata", true) || u.contains("dash-mpd", true) || u.contains("nextclickcdn", true)
                        }
                    }
                    var fullPlayerScript = ""
                    if (!hasAnyStreamYet && domIframesNow.isEmpty()) {
                        val dumpLatch = CountDownLatch(1)
                        val dumpRef = AtomicReference("")
                        mainHandler.post {
                            val wv = activeWebView
                            if (wv == null) {
                                dumpLatch.countDown()
                            } else {
                                val dumpJs = "(function(){try{" +
                                    "return Array.from(document.querySelectorAll('script:not([src])')).map(function(s){return (s.textContent||'').trim();}).filter(function(t){return t.length>0&&t.indexOf('histats')===-1&&t.indexOf('_Hasync')===-1&&t.indexOf('dtscout')===-1&&t.indexOf('tynt')===-1&&t.indexOf('gtag(')===-1&&t.indexOf('adsbygoogle')===-1&&t.indexOf(\"querySelector('.image-bg')\")===-1;}).join(' || ').replace(/\\s+/g,' ').slice(0,14000);" +
                                    "}catch(e){return '';}})();"
                                wv.evaluateJavascript(dumpJs) { raw ->
                                    dumpRef.set(raw.orEmpty())
                                    dumpLatch.countDown()
                                }
                            }
                        }
                        dumpLatch.await(1_800L, TimeUnit.MILLISECONDS)
                        val rawDump = dumpRef.get().orEmpty()
                        if (rawDump.isNotBlank() && rawDump != "null" && rawDump != "\"\"") {
                            fullPlayerScript = runCatching {
                                if (rawDump.startsWith("\"")) JSONObject("{\"v\":$rawDump}").getString("v") else rawDump
                            }.getOrDefault("")
                        }
                    }

                    mainHandler.post {
                        runCatching {
                            activeWebView?.evaluateJavascript(
                                "(function(){try{if(window.__cs4SilenceMedia){window.__cs4SilenceMedia();}" +
                                    "document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();m.muted=true;m.volume=0;}catch(e){}});" +
                                    "}catch(e){}})();",
                                null
                            )
                        }
                    }

                    if (lastTitle.isNotBlank()) {
                        trace.appendLine("WebView title: $lastTitle")
                    }
                    if (lastLoc.isNotBlank()) {
                        trace.appendLine("WebView url: $lastLoc (vp=$lastViewport)")
                    }
                    trace.appendLine("WebView clickAttempts: $clickAttempts")
                    val domIframes = synchronized(capturedDomIframes) { capturedDomIframes.toList() }
                    if (domIframes.isNotEmpty()) {
                        trace.appendLine("WebView DOM iframes: ${domIframes.joinToString()}")
                    }
                    infoObj?.optJSONArray("scrs")?.let { scrs ->
                        val scrList = (0 until scrs.length()).mapNotNull { scrs.optString(it).takeIf { s -> s.isNotBlank() } }
                        if (scrList.isNotEmpty()) {
                            trace.appendLine("WebView DOM scripts: ${scrList.joinToString()}")
                        }
                    }
                    infoObj?.optJSONArray("btns")?.let { btns ->
                        for (i in 0 until btns.length()) {
                            val b = btns.optString(i)
                            if (b.isNotBlank() && !lastButtons.contains(b)) lastButtons.add(b)
                        }
                    }
                    if (lastButtons.isNotEmpty()) {
                        trace.appendLine("WebView DOM buttons: ${lastButtons.joinToString()}")
                    }
                    val dbgNet = synchronized(capturedDebugNet) { capturedDebugNet.toList() }
                    if (dbgNet.isNotEmpty()) {
                        trace.appendLine("WebView net (${dbgNet.size}): ${dbgNet.take(15).joinToString()}")
                    }
                    if (lastJsErrors.isNotBlank()) {
                        trace.appendLine("WebView JS errors: $lastJsErrors")
                    }
                    if (lastFormHtml.isNotBlank() && domIframes.isEmpty()) {
                        trace.appendLine("WebView form: $lastFormHtml")
                    }
                    if (fullPlayerScript.isNotBlank() && domIframes.isEmpty()) {
                        trace.appendLine("WebView inline JS full (${fullPlayerScript.length}): $fullPlayerScript")
                    }
                    val apiDiagnostics = getCapturedApiDiagnostics()
                    if (apiDiagnostics.isNotEmpty()) {
                        trace.appendLine("WebView API diagnostics (${apiDiagnostics.size}):")
                        apiDiagnostics.forEach { trace.appendLine("  $it") }
                    }
                    if (capturedApiHeaders.isNotEmpty()) {
                        trace.appendLine("WebView captured API headers: $capturedApiHeaders")
                    }
                    val finalUrls = synchronized(capturedUrls) { capturedUrls.toList() }
                    if (finalUrls.isNotEmpty()) {
                        trace.appendLine("WebView network URLs (${finalUrls.size}): ${finalUrls.take(15).joinToString()}")
                    }
                    cont.resume(finalUrls)
                }.onFailure {
                    cont.resume(emptyList())
                }
            }
        }

    suspend fun fetchAsync(
        url: String,
        rangeHeader: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): WebFetchResult =
        suspendCoroutine { cont ->
            workerPool.execute {
                cont.resume(fetchSync(url, rangeHeader, extraHeaders))
            }
        }

    fun fetchSync(
        url: String,
        rangeHeader: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): WebFetchResult {
        val wv = activeWebView ?: return WebFetchResult(-1, "", "", "", ByteArray(0), "No active WebView")
        val id = reqCounter.getAndIncrement()
        val pf = PendingFetch()
        pending[id] = pf

        val quotedUrl = JSONObject.quote(url)
        val headersScript = buildString {
            extraHeaders.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) {
                    append("hdrs[").append(JSONObject.quote(k)).append("]=").append(JSONObject.quote(v)).append(";")
                }
            }
            if (!rangeHeader.isNullOrBlank()) {
                append("hdrs['Range']=").append(JSONObject.quote(rangeHeader)).append(";")
            }
        }

        val js = "(function(){var rid=$id;var hdrs={};$headersScript" +
            "fetch($quotedUrl,{method:'GET',headers:hdrs,credentials:'same-origin'})" +
            ".then(function(r){var ct=r.headers.get('content-type')||'';var cr=r.headers.get('content-range')||'';var srv=r.headers.get('server')||'';" +
            "return r.arrayBuffer().then(function(buf){var bytes=new Uint8Array(buf);var parts=[];" +
            "for(var i=0;i<bytes.length;i+=4096){parts.push(String.fromCharCode.apply(null,bytes.subarray(i,i+4096)));}" +
            "window.CS4WVBridge.onOk(rid,r.status,ct,cr,srv,btoa(parts.join('')));});})" +
            ".catch(function(e){window.CS4WVBridge.onErr(rid,String(e));});})();"

        mainHandler.post {
            runCatching { wv.evaluateJavascript(js, null) }.onFailure { err ->
                pending.remove(id)?.let {
                    it.ref.set(WebFetchResult(-1, "", "", "", ByteArray(0), err.message ?: "evaluateJavascript failed"))
                    it.latch.countDown()
                }
            }
        }
        val completed = pf.latch.await(18_000L, TimeUnit.MILLISECONDS)
        if (!completed) {
            pending.remove(id)
            return WebFetchResult(-1, "", "", "", ByteArray(0), "WebView fetch timeout")
        }
        return pf.ref.get() ?: WebFetchResult(-1, "", "", "", ByteArray(0), "Empty WebView result")
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun discoverDemoKeyInWebView(
        context: Context,
        pageUrl: String,
        failedKey: String,
        trace: StringBuilder
    ): String? =
        suspendCoroutine { cont ->
            val resumed = AtomicBoolean(false)
            fun finishWith(key: String?) {
                if (resumed.compareAndSet(false, true)) {
                    cont.resume(key)
                }
            }
            workerPool.execute {
                var tempWv: WebView? = null
                runCatching {
                    val demoRegex = Regex("DEMO_[A-Za-z0-9_-]{4,32}")
                    val foundRef = AtomicReference<String?>(null)
                    val pageLatch = CountDownLatch(1)

                    mainHandler.post {
                        val wv = WebView(context.applicationContext)
                        tempWv = wv
                        wv.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        }
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val u = request?.url?.toString().orEmpty()
                                demoRegex.find(u)?.value?.let { cand ->
                                    if (cand != failedKey && foundRef.get() == null) {
                                        foundRef.compareAndSet(null, cand)
                                    }
                                }
                                if (u.contains("palledanswer", true)) {
                                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                return null
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                pageLatch.countDown()
                            }
                        }
                        wv.loadUrl(pageUrl)
                    }

                    pageLatch.await(5_000L, TimeUnit.MILLISECONDS)
                    for (attempt in 0 until 10) {
                        if (foundRef.get() != null) break
                        Thread.sleep(500L)
                        val evalLatch = CountDownLatch(1)
                        val evalRef = AtomicReference("")
                        val tryClick = attempt == 1
                        mainHandler.post {
                            val wv = tempWv
                            if (wv == null) {
                                evalLatch.countDown()
                            } else {
                                val clickJs = if (tryClick) {
                                    "var btns=Array.from(document.querySelectorAll('button,[role=button],a'));" +
                                        "var db=btns.find(function(b){var t=(b.innerText||b.textContent||'').toLowerCase();return t.indexOf('demo')!==-1||t.indexOf('preview')!==-1||t.indexOf('generate')!==-1;});" +
                                        "if(db&&db.tagName==='BUTTON'){db.click();}"
                                } else ""
                                val js = "(function(){try{$clickJs" +
                                    "var ifr=Array.from(document.querySelectorAll('iframe')).map(function(x){return x.src||'';}).join(' ');" +
                                    "var ls='';try{ls=JSON.stringify(localStorage);}catch(e){}" +
                                    "var html=document.documentElement?(document.documentElement.innerHTML||''):'';" +
                                    "var res=(window.performance&&performance.getEntriesByType)?performance.getEntriesByType('resource').map(function(e){return e.name;}):'';" +
                                    "return ifr+' '+ls+' '+res+' '+html.slice(0,16000);}catch(e){return '';}})();"
                                wv.evaluateJavascript(js) { raw ->
                                    evalRef.set(raw.orEmpty())
                                    evalLatch.countDown()
                                }
                            }
                        }
                        evalLatch.await(1_500L, TimeUnit.MILLISECONDS)
                        val blob = evalRef.get().orEmpty()
                        demoRegex.findAll(blob).map { it.value }.forEach { cand ->
                            if (cand != failedKey && foundRef.get() == null) {
                                foundRef.compareAndSet(null, cand)
                            }
                        }
                        if (foundRef.get() != null) break
                    }

                    val found = foundRef.get()
                    trace.appendLine("DemoKey WV [$pageUrl] -> ${found ?: "none"}")
                    mainHandler.post {
                        runCatching {
                            tempWv?.stopLoading()
                            tempWv?.destroy()
                            tempWv = null
                        }
                    }
                    finishWith(found)
                }.onFailure { err ->
                    trace.appendLine("DemoKey WV error: ${err.message}")
                    mainHandler.post {
                        runCatching {
                            tempWv?.stopLoading()
                            tempWv?.destroy()
                            tempWv = null
                        }
                    }
                    finishWith(null)
                }
            }
        }
}

private object LocalHlsProxy {
    private data class DashSession(
        val baseDirUrl: String,
        val manifestUrl: String,
        val headers: Map<String, String>
    )

    private val pool = Executors.newCachedThreadPool()
    private val dashSessions = ConcurrentHashMap<String, DashSession>()
    private val dashCounter = AtomicLong(1L)

    private val proxyClient by lazy {
        app.baseClient.newBuilder()
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    @Synchronized
    fun ensureStarted(): String {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && port > 0) {
            return "http://127.0.0.1:$port"
        }
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        val baseUrl = "http://127.0.0.1:$port"
        pool.execute {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                pool.execute { handleClient(client, baseUrl) }
            }
        }
        return baseUrl
    }

    fun registerDashSession(manifestUrl: String, headers: Map<String, String>): String {
        val base = ensureStarted()
        val id = "d${dashCounter.getAndIncrement()}"
        val baseDir = manifestUrl.substringBeforeLast('/') + "/"
        dashSessions[id] = DashSession(baseDir, manifestUrl, headers)
        val fileName = manifestUrl.substringAfterLast('/').substringBefore('?').ifBlank { "manifest.mpd" }
        return "$base/dash/$id/$fileName"
    }

    private fun resolveRelativeUrl(baseDirUrl: String, relPart: String): String {
        val hostRoot = Regex("https?://[^/]+").find(baseDirUrl)?.value.orEmpty()
        return when {
            relPart.startsWith("http://", true) || relPart.startsWith("https://", true) -> relPart
            relPart.startsWith("//") -> "https:$relPart"
            relPart.startsWith("/") -> "$hostRoot$relPart"
            else -> "${baseDirUrl.trimEnd('/')}/$relPart"
        }
    }

    private fun handleClient(socket: Socket, proxyBase: String) {
        socket.use { sock ->
            sock.soTimeout = 25_000
            val reader = BufferedInputStream(sock.getInputStream()).bufferedReader(Charsets.UTF_8)
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val path = parts.getOrNull(1) ?: "/"
            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            var targetUrl = ""
            var extraHeaders: Map<String, String> = emptyMap<String, String>()
            var dashSessionId: String? = null
            var dashSession: DashSession? = null

            if (path.startsWith("/dash/")) {
                val afterDash = path.removePrefix("/dash/")
                val slashIdx = afterDash.indexOf('/')
                if (slashIdx <= 0) {
                    writeHttp(sock, 400, "text/plain", "", ByteArray(0), method)
                    return
                }
                val sid = afterDash.substring(0, slashIdx)
                val relPart = afterDash.substring(slashIdx + 1)
                val sess = dashSessions[sid]
                if (sess == null) {
                    writeHttp(sock, 404, "text/plain", "", ByteArray(0), method)
                    return
                }
                dashSessionId = sid
                dashSession = sess
                extraHeaders = sess.headers
                targetUrl = if (relPart.substringBefore('?').endsWith(".mpd", ignoreCase = true)) {
                    sess.manifestUrl
                } else {
                    resolveRelativeUrl(sess.baseDirUrl, relPart)
                }
            } else {
                val encodedTarget = path.substringAfter("?u=", "").substringBefore("&")
                if (encodedTarget.isBlank()) {
                    writeHttp(sock, 400, "text/plain", "", ByteArray(0), method)
                    return
                }
                targetUrl = URLDecoder.decode(encodedTarget, "UTF-8")
            }

            var status = -1
            var ct = ""
            var cr = ""
            var bytes = ByteArray(0)
            var errMsg: String? = null

            // 1) Thử OkHttp trước (dùng proxyClient tắt CookieJar để giữ nguyên Cookie Edge-Cache)
            runCatching {
                val reqBuilder = okhttp3.Request.Builder().url(targetUrl)
                val hasCustomUa = extraHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }
                if (!hasCustomUa) {
                    reqBuilder.header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
                }
                extraHeaders.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) {
                        reqBuilder.header(k, v)
                    }
                }
                if (dashSession == null && extraHeaders.keys.none { it.equals("Referer", ignoreCase = true) }) {
                    reqBuilder.header("Referer", "https://codespecters.com/")
                    reqBuilder.header("Origin", "https://codespecters.com")
                }
                if (!rangeHeader.isNullOrBlank()) {
                    reqBuilder.header("Range", rangeHeader)
                }
                proxyClient.newCall(reqBuilder.build()).execute().use { resp ->
                    status = resp.code
                    ct = resp.header("Content-Type").orEmpty()
                    cr = resp.header("Content-Range").orEmpty()
                    bytes = resp.body?.bytes() ?: ByteArray(0)
                }
            }.onFailure { err ->
                errMsg = err.message
            }

            // 2) Fallback sang WebView fetch() nếu không có Cookie đặc biệt và OkHttp lỗi/403
            if ((status !in 200..299 || bytes.isEmpty()) && !extraHeaders.containsKey("Cookie")) {
                val result = WebViewStreamBridge.fetchSync(targetUrl, rangeHeader, extraHeaders)
                status = result.status
                ct = result.contentType
                cr = result.contentRange
                bytes = result.bytes
                errMsg = result.error
            }

            if (status !in 200..299 || bytes.isEmpty()) {
                val errBody = (errMsg ?: "Proxy HTTP $status").toByteArray(Charsets.UTF_8)
                writeHttp(sock, if (status in 400..599) status else 502, "text/plain", "", errBody, method)
                return
            }

            val headAscii = String(bytes, 0, minOf(bytes.size, 256), Charsets.ISO_8859_1)
            val isM3u8 = targetUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ||
                ct.contains("mpegurl", ignoreCase = true) ||
                headAscii.trimStart().startsWith("#EXTM3U")
            val isMpd = targetUrl.substringBefore('?').endsWith(".mpd", ignoreCase = true) ||
                ct.contains("dash+xml", ignoreCase = true) ||
                headAscii.contains("<MPD", ignoreCase = true)

            if (isM3u8) {
                val rewritten = rewriteM3u8(String(bytes, Charsets.UTF_8), targetUrl, proxyBase)
                writeHttp(
                    sock,
                    200,
                    "application/vnd.apple.mpegurl; charset=utf-8",
                    "",
                    rewritten.toByteArray(Charsets.UTF_8),
                    method
                )
            } else if (isMpd && dashSession != null && dashSessionId != null) {
                val rewritten = rewriteMpd(String(bytes, Charsets.UTF_8), dashSessionId, dashSession, proxyBase)
                writeHttp(
                    sock,
                    200,
                    "application/dash+xml; charset=utf-8",
                    "",
                    rewritten.toByteArray(Charsets.UTF_8),
                    method
                )
            } else {
                writeHttp(
                    sock,
                    status,
                    ct.ifBlank { "application/octet-stream" },
                    cr,
                    bytes,
                    method
                )
            }
        }
    }

    private fun rewriteMpd(raw: String, sessionId: String, session: DashSession, proxyBase: String): String {
        val baseUrlRegex = Regex("<BaseURL([^>]*)>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
        return baseUrlRegex.replace(raw) { m ->
            val attrs = m.groupValues[1]
            val inner = m.groupValues[2].trim()
            val cleanInner = inner.substringBefore('?')
            val rewritten = when {
                inner.contains("nextclickcdn", ignoreCase = true) -> {
                    "$proxyBase/dash/$sessionId/"
                }
                inner.startsWith("http://", true) || inner.startsWith("https://", true) -> {
                    val subId = "d${dashCounter.getAndIncrement()}"
                    if (cleanInner.endsWith(".mp4", true) || cleanInner.endsWith(".m4s", true) ||
                        cleanInner.endsWith(".webm", true) || cleanInner.endsWith(".mkv", true)
                    ) {
                        val baseDir = inner.substringBeforeLast('/') + "/"
                        val fileName = inner.substringAfterLast('/')
                        dashSessions[subId] = DashSession(baseDir, session.manifestUrl, session.headers)
                        "$proxyBase/dash/$subId/$fileName"
                    } else {
                        val normBase = if (inner.endsWith("/")) inner else "$inner/"
                        dashSessions[subId] = DashSession(normBase, session.manifestUrl, session.headers)
                        "$proxyBase/dash/$subId/"
                    }
                }
                else -> inner
            }
            "<BaseURL$attrs>$rewritten</BaseURL>"
        }
    }

    fun rewriteM3u8(raw: String, sourceUrl: String, proxyBase: String): String {
        val baseDir = sourceUrl.substringBeforeLast('/')
        val hostRoot = Regex("https?://[^/]+").find(sourceUrl)?.value.orEmpty()
        fun resolveAbs(u: String): String = when {
            u.startsWith("http://", true) || u.startsWith("https://", true) -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$hostRoot$u"
            else -> "$baseDir/$u"
        }
        fun wrap(abs: String): String = "$proxyBase/proxy?u=${URLEncoder.encode(abs, "UTF-8")}"

        return raw.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                        val abs = resolveAbs(m.groupValues[1])
                        "URI=\"${wrap(abs)}\""
                    }
                }
                else -> wrap(resolveAbs(trimmed))
            }
        }
    }

    private fun writeHttp(
        sock: Socket,
        status: Int,
        contentType: String,
        contentRange: String,
        body: ByteArray,
        method: String
    ) {
        val statusText = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val headers = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (contentRange.isNotBlank()) append("Content-Range: $contentRange\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = sock.getOutputStream()
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (!method.equals("HEAD", ignoreCase = true) && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }
}

data class CodeSpectersData(
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val isSeries: Boolean = false,
    val season: Int? = null,
    val episode: Int? = null
) {
    fun toJsonString(): String = JSONObject().apply {
        tmdbId?.let { put("tmdbId", it) }
        imdbId?.let { put("imdbId", it) }
        put("isSeries", isSeries)
        season?.let { put("season", it) }
        episode?.let { put("episode", it) }
    }.toString()

    companion object {
        fun fromJson(raw: String): CodeSpectersData? = runCatching {
            val obj = JSONObject(raw)
            CodeSpectersData(
                tmdbId = obj.optString("tmdbId").takeIf { it.isNotBlank() },
                imdbId = obj.optString("imdbId").takeIf { it.isNotBlank() },
                isSeries = obj.optBoolean("isSeries", false),
                season = if (obj.has("season")) obj.optInt("season") else null,
                episode = if (obj.has("episode")) obj.optInt("episode") else null
            )
        }.getOrNull()
    }
}

class CodeSpectersProvider : MainAPI() {
    override var mainUrl = "https://api.codespecters.com"
    override var name = "CodeSpecters"
    override val hasMainPage = true
    override var lang = "en"
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val cinemetaBase = "https://v3-cinemeta.strem.io"
    private val cfKiller = CloudflareKiller()

    override val mainPage = mainPageOf(
        "$cinemetaBase/catalog/movie/top.json" to "Phim lẻ nổi bật",
        "$cinemetaBase/catalog/series/top.json" to "Phim bộ nổi bật",
        "$cinemetaBase/catalog/movie/year.json" to "Phim mới phát hành",
        "$cinemetaBase/catalog/series/imdbRating.json" to "Series đánh giá cao"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val skip = (page - 1) * 20
        val pagedUrl = if (page <= 1) request.data else request.data.replace(".json", "/skip=$skip.json")
        val json = JSONObject(app.get(pagedUrl).text)
        val metas = json.optJSONArray("metas") ?: return newHomePageResponse(request.name, emptyList(), false)
        val items = parseCinemetaList(metas)
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.size >= 20
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()

        if (clean.all { it.isDigit() } || clean.startsWith("tt", ignoreCase = true)) {
            return listOf(
                newMovieSearchResponse(
                    name = "CodeSpecters Direct #$clean",
                    url = "direct://movie/$clean",
                    type = TvType.Movie
                )
            )
        }

        val encoded = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        val results = mutableListOf<SearchResponse>()
        listOf("movie", "series").forEach { mediaType ->
            runCatching {
                val json = JSONObject(app.get("$cinemetaBase/catalog/$mediaType/top/search=$encoded.json").text)
                json.optJSONArray("metas")?.let { results += parseCinemetaList(it) }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        return try {
            var resolvedUrl = url
            if (url.startsWith("direct://")) {
                val id = url.substringAfterLast("/")
                if (id.startsWith("tt", ignoreCase = true)) {
                    val movieMetaUrl = "$cinemetaBase/meta/movie/$id.json"
                    val seriesMetaUrl = "$cinemetaBase/meta/series/$id.json"
                    val movieObj = runCatching { JSONObject(app.get(movieMetaUrl).text).optJSONObject("meta") }.getOrNull()
                    val seriesObj = if (movieObj == null) {
                        runCatching { JSONObject(app.get(seriesMetaUrl).text).optJSONObject("meta") }.getOrNull()
                    } else null
                    if (movieObj != null) {
                        resolvedUrl = movieMetaUrl
                    } else if (seriesObj != null) {
                        resolvedUrl = seriesMetaUrl
                    }
                }
                if (resolvedUrl.startsWith("direct://")) {
                    val payload = CodeSpectersData(
                        tmdbId = id.takeIf { it.all(Char::isDigit) },
                        imdbId = id.takeIf { it.startsWith("tt", true) }
                    ).toJsonString()
                    return newMovieLoadResponse(
                        name = "CodeSpecters #$id",
                        url = url,
                        type = TvType.Movie,
                        dataUrl = payload
                    )
                }
            }

            val isSeries = resolvedUrl.contains("/series/")
            val metaType = if (isSeries) "series" else "movie"
            val id = resolvedUrl.substringAfterLast("/").substringBefore(".json")
            val metaUrl = "$cinemetaBase/meta/$metaType/$id.json"
            val meta = JSONObject(app.get(metaUrl).text).getJSONObject("meta")

            val title = meta.optString("name", "CodeSpecters Title")
            val poster = meta.optString("poster").takeIf { it.isNotBlank() }
            val backdrop = meta.optString("background").takeIf { it.isNotBlank() }
            val plot = meta.optString("description").takeIf { it.isNotBlank() }
            val year = Regex("(\\d{4})").find(meta.optString("releaseInfo"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            val tmdbId = meta.optString("moviedb_id").takeIf { it.isNotBlank() && it != "0" }
            val imdbId = meta.optString("imdb_id").ifBlank { id }.takeIf { it.startsWith("tt") }

            if (isSeries) {
                val videos = meta.optJSONArray("videos")
                val episodes = buildList {
                    if (videos != null) {
                        for (i in 0 until videos.length()) {
                            val epObj = videos.getJSONObject(i)
                            val seasonNum = epObj.optInt("season", 1)
                            val epNum = epObj.optInt("episode", i + 1)
                            if (seasonNum <= 0) continue
                            val epData = CodeSpectersData(
                                tmdbId = tmdbId,
                                imdbId = imdbId,
                                isSeries = true,
                                season = seasonNum,
                                episode = epNum
                            ).toJsonString()
                            add(
                                newEpisode(epData) {
                                    this.name = epObj.optString("title", "Episode $epNum")
                                    this.season = seasonNum
                                    this.episode = epNum
                                    this.posterUrl = epObj.optString("thumbnail").takeIf { it.isNotBlank() }
                                    this.description = epObj.optString("overview").takeIf { it.isNotBlank() }
                                }
                            )
                        }
                    }
                }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

                newTvSeriesLoadResponse(title, resolvedUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                }
            } else {
                val movieData = CodeSpectersData(
                    tmdbId = tmdbId,
                    imdbId = imdbId,
                    isSeries = false
                ).toJsonString()
                newMovieLoadResponse(title, resolvedUrl, TvType.Movie, movieData) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                }
            }
        } catch (t: Throwable) {
            copyErrorToClipboard("load", t, url)
            throw ErrorLoadingException("CS4 Error (copied): ${t.message}")
        }
    }

    private fun parseCinemetaList(metas: org.json.JSONArray): List<SearchResponse> = buildList {
        for (i in 0 until metas.length()) {
            val item = metas.getJSONObject(i)
            val id = item.optString("id")
            val title = item.optString("name")
            if (id.isBlank() || title.isBlank()) continue
            val typeStr = item.optString("type", "movie")
            val isSeries = typeStr.equals("series", ignoreCase = true)
            val poster = item.optString("poster").takeIf { it.isNotBlank() }
            val year = Regex("(\\d{4})").find(item.optString("releaseInfo"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            val detailUrl = "$cinemetaBase/meta/$typeStr/$id.json"
            if (isSeries) {
                add(
                    newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year = year
                    }
                )
            } else {
                add(
                    newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                        this.posterUrl = poster
                        this.year = year
                    }
                )
            }
        }
    }

    private val pageHeaders = mapOf(
        "Referer" to "https://codespecters.com/",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        "Origin" to "https://codespecters.com",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9,vi-VN;q=0.8",
    )

    private val mediaUserAgent = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val customCookies = mapOf<String, String>(
        // Add non-empty cf_clearance or session cookies here
    )

    private val activeCookies: Map<String, String>
        get() = customCookies.filterValues { it.isNotBlank() }

    private val serverHints = listOf("NexStream Primary (HLS)", "NexStream Mirror (WebView)", "NexStream Backup (Direct)")

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = CodeSpectersData.fromJson(data)
        val id = payload?.tmdbId?.takeIf { it.isNotBlank() }
            ?: payload?.imdbId?.takeIf { it.isNotBlank() }
            ?: Regex("/(?:movie|tv)/([^/?#-]+)").find(data)?.groupValues?.getOrNull(1)
            ?: "597"
        val season = payload?.season
        val episode = payload?.episode
        val embedUrl = when {
            data.startsWith("http", ignoreCase = true) -> fixUrl(data)
            payload?.isSeries == true && season != null && episode != null -> {
                val s = season
                val e = episode
                "$mainUrl/embed/tv/$id/$s/$e?apikey=nx_595d57e8f6b66ac4cb455f62059fcd2c"
            }
            else -> "$mainUrl/embed/movie/$id?apikey=nx_595d57e8f6b66ac4cb455f62059fcd2c"
        }
        return extractFromSource(
            embedUrl = embedUrl,
            idForSubs = payload?.imdbId?.takeIf { it.isNotBlank() } ?: id,
            season = season,
            episode = episode,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }

    private suspend fun extractFromSource(
        embedUrl: String,
        idForSubs: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val trace = StringBuilder()
        var effectiveEmbedUrl = embedUrl
        val initialDemoKey = getRawQueryParam(effectiveEmbedUrl, "apikey").orEmpty()
        if (initialDemoKey.startsWith("DEMO_", ignoreCase = true)) {
            val cached = cachedDemoApiKey
            if (!cached.isNullOrBlank() && cached != initialDemoKey) {
                effectiveEmbedUrl = replaceQueryParam(effectiveEmbedUrl, "apikey", cached)
            }
        }
        trace.appendLine("EmbedURL: $effectiveEmbedUrl")
        var emittedCount = 0
        var hasHttpFailure = false
        val capturedIframes = mutableListOf<String>()
        val capturedResources = mutableListOf<String>()
        val interceptedHeaders = linkedMapOf<String, String>()

        return try {
            var response = app.get(
                url = effectiveEmbedUrl,
                headers = pageHeaders,
                cookies = activeCookies, interceptor = cfKiller
            )
            trace.appendLine("GET embed -> HTTP ${response.code}, finalUrl=${response.url}, len=${response.text.length}")
            var normalizedHtml = response.text.replace("\\/", "/")
            if (normalizedHtml.length <= 2500) {
                trace.appendLine("EmbedHTML: $normalizedHtml")
            } else {
                val scriptSrcs = Regex("<script[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                    .findAll(normalizedHtml).map { it.groupValues[1] }.distinct().take(6).toList()
                if (scriptSrcs.isNotEmpty()) {
                    trace.appendLine("Embed scripts: ${scriptSrcs.joinToString()}")
                }
                val inlineApiClues = Regex("(?:fetch\\s*\\([^)]{1,120}|/api/[A-Za-z0-9_/?=&{}$-]{1,100})")
                    .findAll(normalizedHtml).map { it.value.replace("\n", " ").trim() }.distinct().take(6).toList()
                if (inlineApiClues.isNotEmpty()) {
                    trace.appendLine("Embed API clues: ${inlineApiClues.joinToString(" | ")}")
                }
            }
            var doc = response.document

            val streamRegex = Regex(
                "https?://[^\\s\"'<>\\\\]+?\\.(?:m3u8|mp4|mpd)(?:\\?[^\\s\"'<>\\\\]*)?",
                RegexOption.IGNORE_CASE
            )
            val discoveredStreams = streamRegex.findAll(normalizedHtml)
                .map { it.value }
                .filter { !isSubtitleUrl(it) }
                .distinct()
                .toMutableList()
            val discoveredSubtitles = linkedMapOf<String, String>()

            fun scanInlineMediaHints(html: String, baseOriginUrl: String) {
                val originRoot = Regex("https?://[^/]+").find(baseOriginUrl)?.value ?: mainUrl
                Regex("\"(?:file|url|src|hls|stream|source)\"\\s*:\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                    .findAll(html)
                    .forEach { m ->
                        val raw = m.groupValues[1].trim()
                        if (raw.isBlank()) return@forEach
                        val abs = when {
                            raw.startsWith("http", true) -> raw
                            raw.startsWith("//") -> "https:$raw"
                            raw.startsWith("/") -> "$originRoot$raw"
                            else -> ""
                        }
                        if (abs.isBlank()) return@forEach
                        val lower = abs.substringBefore('?').lowercase()
                        if (isSubtitleUrl(abs)) {
                            discoveredSubtitles.putIfAbsent(abs, "")
                        } else if ((lower.endsWith(".m3u8") || lower.endsWith(".mp4") || lower.endsWith(".mpd") ||
                                abs.contains("/m3u8", true) || abs.contains("/hls/", true) ||
                                abs.contains("/playlist", true) || abs.contains("/master", true)) &&
                            !lower.endsWith(".js") && !lower.endsWith(".css") && !lower.endsWith(".png") &&
                            !lower.endsWith(".jpg") && !lower.endsWith(".svg") && !lower.endsWith(".ico") &&
                            !discoveredStreams.contains(abs)
                        ) {
                            discoveredStreams += abs
                        }
                    }
                Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
                    .findAll(html)
                    .forEach { m -> discoveredSubtitles.putIfAbsent(m.value, "") }
            }
            scanInlineMediaHints(normalizedHtml, effectiveEmbedUrl)

            // 1) Soi JS bundle nếu site dùng cơ chế VidNext (/api/stream/v1/ + x-player-key)
            val cleanEmbedPath = effectiveEmbedUrl.substringBefore("?")
            val isVidNextTarget = mainUrl.contains("vidnext", true) || normalizedHtml.contains("/api/stream/v1/", true)
            val isCodeSpectersTarget = !isVidNextTarget && (
                mainUrl.contains("codespecters", true) ||
                cleanEmbedPath.contains("/embed/movie/", true) ||
                cleanEmbedPath.contains("/embed/tv/", true) ||
                normalizedHtml.contains("/api/movie/", true) ||
                normalizedHtml.contains("/api/tv/", true)
            )
            val bundlePath = if (isVidNextTarget) {
                Regex("src=\"(/assets/[^\"]+\\.js)\"").find(normalizedHtml)?.groupValues?.getOrNull(1)
            } else null
            val discoveredSourceIds = linkedSetOf("f3xr")
            var playerKey: String? = null
            if (bundlePath != null) {
                val bundleUrl = fixUrl(bundlePath)
                val cacheKey = "$bundleUrl#v4"
                val cachedClues = cachedBundleClues[cacheKey]
                val cachedKey = cachedBundleKeys[cacheKey]
                if (cachedClues != null && !cachedKey.isNullOrBlank()) {
                    playerKey = cachedKey
                    trace.appendLine("JS playerKey (cached): ${cachedKey.take(12)}... (len=${cachedKey.length})")
                    trace.appendLine("JS bundle clues (cached): $cachedClues")
                    Regex("source=([A-Za-z0-9_-]{2,14})(?:[\"'`&]|\\s|$)").findAll(cachedClues).forEach {
                        val sId = it.groupValues[1]
                        if (sId !in setOf("null", "imdb_id", "tmdb", "true", "false")) {
                            discoveredSourceIds.add(sId)
                        }
                    }
                } else {
                    runCatching {
                        app.get(
                            url = bundleUrl,
                            headers = pageHeaders,
                            cookies = activeCookies,
                            timeout = 6L
                        ).text
                    }.getOrNull()?.let { jsText ->
                        val directKey = Regex("[\"']x-player-key[\"']\\s*:\\s*[\"']([A-Za-z0-9_-]{16,128})[\"']", RegexOption.IGNORE_CASE)
                            .find(jsText)?.groupValues?.getOrNull(1)
                        val varName = Regex("[\"']x-player-key[\"']\\s*:\\s*([A-Za-z_$][A-Za-z0-9_$]*)", RegexOption.IGNORE_CASE)
                            .find(jsText)?.groupValues?.getOrNull(1)
                        val varValue = if (!varName.isNullOrBlank()) {
                            Regex("(?:^|[,;\\s])" + Regex.escape(varName) + "\\s*=\\s*[\"'`]([A-Za-z0-9_-]{16,128})[\"'`]")
                                .find(jsText)?.groupValues?.getOrNull(1)
                        } else null
                        val hex64Fallback = Regex("[\"'`]([a-f0-9]{64})[\"'`]", RegexOption.IGNORE_CASE)
                            .find(jsText)?.groupValues?.getOrNull(1)
                        playerKey = directKey ?: varValue ?: hex64Fallback
                        if (!playerKey.isNullOrBlank()) {
                            cachedBundleKeys[cacheKey] = playerKey!!
                            trace.appendLine("JS playerKey (${varName ?: "hex"}): ${playerKey!!.take(12)}... (len=${playerKey!!.length})")
                        } else {
                            trace.appendLine("JS playerKey NOT found (var=$varName)")
                        }

                        val apiMatches = Regex("[`\"']([^`\"'\\s]{0,60}(?:/api/stream|source=|dash-mpd|nextclickcdn)[^`\"'\\s]{0,80})[`\"']", RegexOption.IGNORE_CASE)
                            .findAll(jsText)
                            .map { it.groupValues[1] }
                            .distinct()
                            .take(10)
                            .toMutableList()
                        Regex("x-player-key|f3xr|/api/stream/v1/|dash-mpd|nextclickcdn|e716f19ab4d25edc", RegexOption.IGNORE_CASE)
                            .findAll(jsText)
                            .take(8)
                            .forEach { m ->
                                val start = maxOf(0, m.range.first - 80)
                                val end = minOf(jsText.length, m.range.last + 260)
                                val snippet = jsText.substring(start, end).replace("\n", " ")
                                apiMatches += "CTX[$snippet]"
                            }
                        val clueSummary = apiMatches.joinToString(" | ")
                        Regex("source=([A-Za-z0-9_-]{2,14})(?:[\"'`&]|\\s|$)").findAll(clueSummary).forEach {
                            val sId = it.groupValues[1]
                            if (sId !in setOf("null", "imdb_id", "tmdb", "true", "false")) {
                                discoveredSourceIds.add(sId)
                            }
                        }
                        cachedBundleClues[cacheKey] = clueSummary
                        trace.appendLine("JS bundle clues (${apiMatches.size}): $clueSummary")
                    }
                }
            }

            // 2) Gọi Stream API trực tiếp (VidNext /api/stream/v1/ hoặc CodeSpecters /api/movie & /api/tv)
            val apiBasePath = if (isVidNextTarget) {
                when {
                    cleanEmbedPath.contains("/tv/") -> {
                        val tvPart = cleanEmbedPath.substringAfter("/tv/").trim('/')
                        val normalizedTv = tvPart.replace("-", "/")
                        "$mainUrl/api/stream/v1/tv/$normalizedTv"
                    }
                    cleanEmbedPath.contains("/movie/") -> {
                        val movieId = cleanEmbedPath.substringAfter("/movie/").trim('/')
                        "$mainUrl/api/stream/v1/movie/$movieId"
                    }
                    else -> ""
                }
            } else ""
            val csEmbedOrigin = Regex("https?://[^/]+").find(effectiveEmbedUrl)?.value ?: mainUrl.trimEnd('/')
            val csApiUrlInitial = if (isCodeSpectersTarget) {
                val queryPart = effectiveEmbedUrl.substringAfter('?', "")
                val qSuffix = if (queryPart.isNotBlank()) "?$queryPart" else ""
                when {
                    cleanEmbedPath.contains("/tv/") -> {
                        val tvPart = cleanEmbedPath.substringAfter("/tv/").trim('/').replace("-", "/")
                        "$csEmbedOrigin/api/tv/$tvPart$qSuffix"
                    }
                    cleanEmbedPath.contains("/movie/") -> {
                        val movieId = cleanEmbedPath.substringAfter("/movie/").trim('/')
                        "$csEmbedOrigin/api/movie/$movieId$qSuffix"
                    }
                    else -> ""
                }
            } else ""

            val apiHeaders = linkedMapOf<String, String>().apply {
                putAll(pageHeaders)
                put("Referer", effectiveEmbedUrl)
                put("Origin", mainUrl)
                put("Accept", "application/json, text/plain, */*")
                if (!playerKey.isNullOrBlank()) {
                    put("x-player-key", playerKey!!)
                }
            }
            val apiQueue = mutableListOf<String>()
            val visitedApi = linkedSetOf<String>()

            fun parseApiJsonBody(body: String, targetStreams: MutableList<String>): Int {
                streamRegex.findAll(body).forEach { m ->
                    if (!isSubtitleUrl(m.value) && !discoveredStreams.contains(m.value) && !targetStreams.contains(m.value)) {
                        targetStreams += m.value
                    }
                }

                // Accept a normal JSON document first, then fall back to NDJSON/SSE:
                // one JSON object or array per non-empty line.
                fun parseJsonRecord(rawText: String): Boolean {
                    var candidate = rawText.trim().removePrefix("\uFEFF").trim()
                    if (candidate.startsWith(")]}',")) {
                        candidate = candidate.substringAfter(',', "").trim()
                    }
                    if (candidate.startsWith("data:", ignoreCase = true)) {
                        candidate = candidate.substringAfter(':').trim()
                    }
                    return when {
                        candidate.startsWith("{") -> runCatching {
                            parseApiJsonNode(
                                JSONObject(candidate),
                                csEmbedOrigin,
                                targetStreams,
                                discoveredStreams,
                                discoveredSubtitles
                            )
                        }.isSuccess
                        candidate.startsWith("[") -> runCatching {
                            parseApiJsonNode(
                                JSONArray(candidate),
                                csEmbedOrigin,
                                targetStreams,
                                discoveredStreams,
                                discoveredSubtitles
                            )
                        }.isSuccess
                        else -> false
                    }
                }

                val trimmed = body.removePrefix("\uFEFF").trim()
                var parsedRecords = 0
                if ((trimmed.startsWith("{") || trimmed.startsWith("[")) && parseJsonRecord(trimmed)) {
                    parsedRecords = 1
                } else {
                    body.lineSequence().forEach { rawLine ->
                        if (parseJsonRecord(rawLine)) parsedRecords++
                    }
                }

                Regex("https?://[^\\s\\"'<>\\\\]+?\\.(?:vtt|srt|ass)(?:\\?[^\\s\\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
                    .findAll(body)
                    .forEach { m -> discoveredSubtitles.putIfAbsent(m.value, "") }

                return parsedRecords
            }

            if (isCodeSpectersTarget && csApiUrlInitial.isNotBlank()) {
                var csApiUrl = csApiUrlInitial
                val csHeaderSets = listOf(
                    linkedMapOf<String, String>().apply {
                        putAll(pageHeaders)
                        put("Referer", effectiveEmbedUrl)
                        put("Origin", csEmbedOrigin)
                        put("Accept", "application/json, text/plain, */*")
                    },
                    linkedMapOf<String, String>().apply {
                        putAll(pageHeaders)
                        put("Accept", "application/json, text/plain, */*")
                    },
                    linkedMapOf<String, String>().apply {
                        put("User-Agent", mediaUserAgent)
                        put("Accept", "application/json, text/plain, */*")
                    }
                ).distinctBy { it["Referer"].orEmpty() + "|" + it["Origin"].orEmpty() }

                var needDemoRefresh = false
                for (hdrs in csHeaderSets) {
                    val apiRes = runCatching {
                        app.get(
                            url = csApiUrl,
                            headers = hdrs,
                            cookies = activeCookies,
                            timeout = 8L
                        )
                    }.getOrNull()
                    if (apiRes != null) {
                        val body = apiRes.text.replace("\\/", "/")
                        trace.appendLine("API [${csApiUrl.removePrefix(csEmbedOrigin)}] -> HTTP ${apiRes.code}, len=${body.length}: ${body.take(2500).replace("\n", " ")}")
                        if (apiRes.code in 200..299 && body.isNotBlank()) {
                            parseApiJsonBody(body, discoveredStreams)
                            if (discoveredStreams.isNotEmpty()) break
                        } else if ((apiRes.code == 401 || apiRes.code == 403) &&
                            (body.contains("Demo key", true) ||
                                getRawQueryParam(csApiUrl, "apikey").orEmpty().startsWith("DEMO_", true))
                        ) {
                            needDemoRefresh = true
                            break
                        }
                    }
                }

                if (needDemoRefresh && discoveredStreams.isEmpty()) {
                    val curKey = getRawQueryParam(csApiUrl, "apikey").orEmpty()
                    val refreshed = refreshCodeSpectersDemoKey(effectiveEmbedUrl, curKey, trace)
                    if (!refreshed.isNullOrBlank()) {
                        effectiveEmbedUrl = replaceQueryParam(effectiveEmbedUrl, "apikey", refreshed)
                        csApiUrl = replaceQueryParam(csApiUrl, "apikey", refreshed)
                        trace.appendLine("Retrying CodeSpecters API with refreshed DemoKey: $csApiUrl")
                        val retryHdrs = linkedMapOf<String, String>().apply {
                            putAll(pageHeaders)
                            put("Referer", effectiveEmbedUrl)
                            put("Origin", csEmbedOrigin)
                            put("Accept", "application/json, text/plain, */*")
                        }
                        runCatching {
                            app.get(url = csApiUrl, headers = retryHdrs, cookies = activeCookies, timeout = 8L)
                        }.onSuccess { retryRes ->
                            val retryBody = retryRes.text.replace("\\/", "/")
                            trace.appendLine("API Retry [${csApiUrl.removePrefix(csEmbedOrigin)}] -> HTTP ${retryRes.code}, len=${retryBody.length}: ${retryBody.take(2500).replace("\n", " ")}")
                            if (retryRes.code in 200..299 && retryBody.isNotBlank()) {
                                parseApiJsonBody(retryBody, discoveredStreams)
                            }
                        }.onFailure { err ->
                            trace.appendLine("API Retry error: ${err.message}")
                        }
                        if (discoveredStreams.isEmpty()) {
                            runCatching {
                                response = app.get(
                                    url = effectiveEmbedUrl,
                                    headers = pageHeaders,
                                    cookies = activeCookies, interceptor = cfKiller
                                )
                                normalizedHtml = response.text.replace("\\/", "/")
                                doc = response.document
                                scanInlineMediaHints(normalizedHtml, effectiveEmbedUrl)
                            }
                        }
                    }
                }
            }

            if (isVidNextTarget && apiBasePath.isNotBlank()) {
                apiQueue.add(apiBasePath)
                discoveredSourceIds.forEach { srcId -> apiQueue.add("$apiBasePath?source=$srcId") }
                var qIdx = 0
                while (qIdx < apiQueue.size && visitedApi.size < 8) {
                    val apiUrl = apiQueue[qIdx++]
                    if (!visitedApi.add(apiUrl)) continue
                    runCatching {
                        val apiRes = app.get(
                            url = apiUrl,
                            headers = apiHeaders,
                            cookies = activeCookies,
                            timeout = 6L
                        )
                        val body = apiRes.text.replace("\\/", "/")
                        val apiPath = apiUrl.removePrefix(mainUrl)
                        trace.appendLine("API [$apiPath] -> HTTP ${apiRes.code}: ${body.take(500).replace("\n", " ")}")
                        parseApiJsonBody(body, discoveredStreams)
                        Regex("\"(?:source|sourceId|id)\"\\s*:\\s*\"([A-Za-z0-9_-]{2,14})\"")
                            .findAll(body)
                            .forEach { m ->
                                val candSrc = m.groupValues[1]
                                if (candSrc !in setOf("null", "true", "false", "movie", "tv", "sub", "auto")) {
                                    discoveredSourceIds.add(candSrc)
                                    val nextUrl = "$apiBasePath?source=$candSrc"
                                    if (!visitedApi.contains(nextUrl) && !apiQueue.contains(nextUrl)) {
                                        apiQueue.add(nextUrl)
                                    }
                                }
                            }
                    }.onFailure { err ->
                        val apiPath = apiUrl.removePrefix(mainUrl)
                        trace.appendLine("API [$apiPath] error: ${err.message}")
                    }
                }
                if (discoveredSubtitles.isEmpty() && apiHeaders.containsKey("x-player-key")) {
                    val subEndpoint = apiBasePath.replace("/api/stream/v1/movie/", "/api/stream/v1/subtitles/")
                        .replace("/api/stream/v1/tv/", "/api/stream/v1/subtitles/")
                    if (subEndpoint != apiBasePath) {
                        runCatching {
                            val subApiRes = app.get(subEndpoint, headers = apiHeaders, cookies = activeCookies, timeout = 4L)
                            val subBody = subApiRes.text.replace("\\/", "/")
                            trace.appendLine("API [${subEndpoint.removePrefix(mainUrl)}] -> HTTP ${subApiRes.code}: ${subBody.take(300).replace("\n", " ")}")
                            Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
                                .findAll(subBody)
                                .forEach { m -> discoveredSubtitles.putIfAbsent(m.value, "") }
                        }
                    }
                }
            }

            // Tách các URL là trang embed/iframe (vd: embedmaster.link/movie/...) ra khỏi link stream trực tiếp
            val embedPageQueue = mutableListOf<String>()
            val visitedEmbedPages = linkedSetOf<String>()
            val initialStreamIter = discoveredStreams.iterator()
            while (initialStreamIter.hasNext()) {
                val cand = initialStreamIter.next()
                if (isLikelyEmbedPageUrl(cand)) {
                    initialStreamIter.remove()
                    if (!embedPageQueue.contains(cand)) embedPageQueue.add(cand)
                }
            }

            if (discoveredStreams.isEmpty() && true) {
                doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
                    val frameSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                    if (frameSrc.isNotBlank() && !frameSrc.startsWith("about:")) {
                        val absFrame = fixUrl(frameSrc)
                        if (!embedPageQueue.contains(absFrame)) embedPageQueue.add(absFrame)
                    }
                }
                trace.appendLine("Embed/iframe targets queued: ${embedPageQueue.size}")
            }

            var webViewTargetUrl = effectiveEmbedUrl
            var webViewPageReferer = pageHeaders["Referer"].orEmpty()
            var embedIdx = 0
            while (embedIdx < embedPageQueue.size && visitedEmbedPages.size < 6 && discoveredStreams.isEmpty()) {
                val targetEmbed = embedPageQueue[embedIdx++]
                if (!visitedEmbedPages.add(targetEmbed)) continue
                if (!capturedIframes.contains(targetEmbed)) capturedIframes.add(targetEmbed)
                if (webViewTargetUrl == effectiveEmbedUrl) {
                    webViewTargetUrl = targetEmbed
                    webViewPageReferer = effectiveEmbedUrl
                }
                val isInteractiveEmbed = targetEmbed.contains("embedmaster", true) ||
                    targetEmbed.contains("embdmstrplayer", true)
                trace.appendLine("Probing embed target: $targetEmbed")
                runCatching {
                    val subRes = if (isInteractiveEmbed) {
                        app.get(
                            url = targetEmbed,
                            headers = pageHeaders + ("Referer" to effectiveEmbedUrl),
                            cookies = activeCookies,
                            timeout = 5L
                        )
                    } else {
                        app.get(
                            url = targetEmbed,
                            headers = pageHeaders + ("Referer" to effectiveEmbedUrl),
                            cookies = activeCookies, interceptor = cfKiller
                        )
                    }
                    val subHtml = subRes.text.replace("\\/", "/")
                    trace.appendLine("Embed target HTTP ${subRes.code}, finalUrl=${subRes.url}, len=${subHtml.length}")
                    val subScripts = Regex("<script[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                        .findAll(subHtml).map { it.groupValues[1] }.distinct().take(6).toList()
                    if (subScripts.isNotEmpty()) {
                        trace.appendLine("Embed target scripts: ${subScripts.joinToString()}")
                    }
                    streamRegex.findAll(subHtml).forEach { m ->
                        if (!isSubtitleUrl(m.value) && !isLikelyEmbedPageUrl(m.value) && !discoveredStreams.contains(m.value)) {
                            discoveredStreams += m.value
                        }
                    }
                    scanInlineMediaHints(subHtml, subRes.url.ifBlank { targetEmbed })
                    // Lọc lại nếu scanInlineMediaHints nhặt được thêm link embed
                    val postIter = discoveredStreams.iterator()
                    while (postIter.hasNext()) {
                        val c = postIter.next()
                        if (isLikelyEmbedPageUrl(c)) {
                            postIter.remove()
                            if (!visitedEmbedPages.contains(c) && !embedPageQueue.contains(c)) embedPageQueue.add(c)
                        }
                    }
                    subRes.document.select("iframe[src], iframe[data-src]").forEach { innerFrame ->
                        val innerSrc = innerFrame.attr("src").ifBlank { innerFrame.attr("data-src") }
                        if (innerSrc.isNotBlank() && !innerSrc.startsWith("about:")) {
                            val absInner = fixUrl(innerSrc)
                            if (!capturedIframes.contains(absInner)) capturedIframes.add(absInner)
                            if (!visitedEmbedPages.contains(absInner) && !embedPageQueue.contains(absInner)) {
                                embedPageQueue.add(absInner)
                            }
                        }
                    }
                }.onFailure { err ->
                    trace.appendLine("Embed target error: ${err.message}")
                }
            }

            if (discoveredStreams.isEmpty()) {
    // FALLBACK 1: Dùng WebViewStreamBridge để load player thật và bắt m3u8/mp4
    val ctx = appContext
    if (ctx != null) {
        trace.appendLine("API parse empty → trying WebViewStreamBridge on: $webViewTargetUrl")
        val bridgeUrls = runCatching {
            WebViewStreamBridge.prepare(
                context = ctx,
                embedUrl = webViewTargetUrl,
                trace = trace,
                blockedHosts = emptySet(),
                pageReferer = webViewPageReferer
            )
        }.getOrDefault(emptyList())
        bridgeUrls.forEach { u ->
            if (!isSubtitleUrl(u) && !discoveredStreams.contains(u) &&
                !isLikelyEmbedPageUrl(u) &&
                (u.contains(".m3u8", true) || u.contains(".mp4", true) ||
                    u.contains(".mpd", true) || u.contains("/api/stream/", true))
            ) {
                discoveredStreams += u
                trace.appendLine("WebViewBridge captured stream: $u")
            }
        }
        WebViewStreamBridge.getCapturedSubtitles().forEach { subUrl ->
            discoveredSubtitles.putIfAbsent(subUrl, "")
        }
        if (discoveredStreams.isNotEmpty()) {
            trace.appendLine("WebViewBridge found ${discoveredStreams.size} streams")
        }
    }

    // FALLBACK 2: WebViewResolver (nếu Bridge không có gì)
    if (discoveredStreams.isEmpty()) {
        val resolverTarget = webViewTargetUrl
        val skipGenericResolver = resolverTarget.contains("embedmaster", true) ||
            resolverTarget.contains("embdmstrplayer", true)
        if (skipGenericResolver) {
            trace.appendLine("Skipping WebViewResolver for interactive embed: $resolverTarget")
        } else {
            trace.appendLine("Running WebViewResolver on: $resolverTarget")
            val resolver = WebViewResolver(
                interceptUrl = Regex("(?:\\.(m3u8|mp4|mpd)(\\?.*)?$|dash-mpd)", RegexOption.IGNORE_CASE),
                additionalUrls = listOf(Regex("codespecters|nexstream|vidnext|stream|cdn|hls|manifest|playlist|master|api|dash-mpd|nextclickcdn|hakunaymatata|workers\\.dev", RegexOption.IGNORE_CASE)),
                userAgent = null,
                useOkhttp = false,
                script = "(function(){setTimeout(function(){var btns=Array.from(document.querySelectorAll('button,[role=button],a.btn,a[class*=btn]'));var dis=btns.find(function(x){var t=(x.innerText||x.textContent||'').toLowerCase();return (t.indexOf('disabled')!==-1||t.indexOf('continue')!==-1||t.indexOf('proceed')!==-1||t.indexOf('i have')!==-1)&&t.indexOf('reload')===-1;});if(dis){dis.click();}var b=document.querySelector('video,.play,[class*=play-btn],[class*=playBtn],button[aria-label*=play i],.vjs-big-play-button,.plyr__control--overlaid');if(b)b.click();},600);var f=Array.from(document.querySelectorAll('iframe')).map(function(x){return 'IFRAME:'+(x.src||x.getAttribute('data-src')||'');});var r=(window.performance&&performance.getEntriesByType)?performance.getEntriesByType('resource').map(function(e){return 'RES:'+e.name;}):[];return f.concat(r).join('\\n');})();",
                scriptCallback = { res ->
                    res.lines().map { it.trim() }.forEach { line ->
                        when {
                            line.startsWith("IFRAME:http") -> {
                                val u = line.removePrefix("IFRAME:")
                                if (!capturedIframes.contains(u)) capturedIframes.add(u)
                            }
                            line.startsWith("RES:http") -> {
                                val u = line.removePrefix("RES:")
                                if (!capturedResources.contains(u)) capturedResources.add(u)
                            }
                        }
                    }
                },
                timeout = 20_000L
            )
            val resolvedDoc = app.get(
                url = resolverTarget,
                headers = pageHeaders,
                cookies = activeCookies,
                interceptor = resolver
            )
            val sniffedUrl = resolvedDoc.url
            val reqHeaders = resolvedDoc.okhttpResponse.request.headers
            for (i in 0 until reqHeaders.size) {
                interceptedHeaders[reqHeaders.name(i)] = reqHeaders.value(i)
            }
            trace.appendLine("WebViewResolver URL: $sniffedUrl")
            trace.appendLine("WebView captured iframes: ${capturedIframes.joinToString()}")
            trace.appendLine("WebView resources (${capturedResources.size}): ${capturedResources.filter { !it.contains("palledanswer") && !it.contains("cloudflareinsights") }.take(10).joinToString()}")
            trace.appendLine("WebView intercepted req headers: $interceptedHeaders")
            if (sniffedUrl.isNotBlank() &&
                sniffedUrl != resolverTarget &&
                !isSubtitleUrl(sniffedUrl)
            ) {
                if (isLikelyEmbedPageUrl(sniffedUrl)) {
                    if (!capturedIframes.contains(sniffedUrl)) capturedIframes.add(sniffedUrl)
                } else {
                    discoveredStreams += sniffedUrl
                }
            }
        }
        }
    }
            trace.appendLine("Discovered streams (${discoveredStreams.size}): ${discoveredStreams.joinToString()}")

            val workingDirectCandidates = mutableListOf<Triple<String, String, Pair<String, Map<String, String>>>>()
            val workingProxyCandidates = mutableListOf<Triple<String, String, String>>()
            val failedCandidates = mutableListOf<Triple<String, String, Pair<String, Map<String, String>>>>()
            val detectedHlsUrls = linkedSetOf<String>()
            val capturedMpdBodies = linkedMapOf<String, String>()

            val limit = if (true) discoveredStreams.size else 1
            discoveredStreams.distinct().take(limit).forEachIndexed { idx, streamUrl ->
                val label = serverHints.getOrElse(idx) { "$name Server #${idx + 1}" }
                probeAndClassifyStream(
                    rawUrl = streamUrl,
                    baseLabel = label,
                    embedUrl = webViewTargetUrl,
                    capturedIframes = capturedIframes,
                    interceptedHeaders = interceptedHeaders,
                    effectiveKey = playerKey,
                    detectedHlsUrls = detectedHlsUrls,
                    capturedMpdBodies = capturedMpdBodies,
                    workingDirectCandidates = workingDirectCandidates,
                    failedCandidates = failedCandidates,
                    trace = trace
                )
            }

            // Nếu chưa có stream HTTP 200 nào, dùng WebViewStreamBridge để đọc nội dung /api/ và bắt link fallback
            if (workingDirectCandidates.isEmpty()) {
                val ctx = appContext
                if (ctx != null) {
                    val targetHost = Regex("https?://([^/:?#]+)", RegexOption.IGNORE_CASE)
                        .find(webViewTargetUrl)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
                    val blockedHosts = failedCandidates.filter { (failedUrl, _, _) ->
                        !isLikelyEmbedPageUrl(failedUrl) &&
                            !visitedEmbedPages.contains(failedUrl) &&
                            !failedUrl.contains("embedmaster", true) &&
                            !failedUrl.contains("embdmstrplayer", true) &&
                            !failedUrl.contains("codespecters", true)
                    }.mapNotNull { (failedUrl, _, _) ->
                        Regex("https?://([^/:?#]+)", RegexOption.IGNORE_CASE)
                            .find(failedUrl)?.groupValues?.getOrNull(1)?.lowercase()
                    }.filter { it != targetHost }.toSet()
                    if (blockedHosts.isNotEmpty()) {
                        trace.appendLine("WebView blocked failed hosts: ${blockedHosts.joinToString()}")
                    }
                    val wvVisitedTargets = linkedSetOf<String>()
                    val wvQueue = mutableListOf(webViewTargetUrl to webViewPageReferer)
                    val allCollectedBridgeUrls = mutableListOf<String>()
                    var wvIdx = 0
                    while (wvIdx < wvQueue.size && wvVisitedTargets.size < 3) {
                        val (curWvUrl, curWvRef) = wvQueue[wvIdx++]
                        if (!wvVisitedTargets.add(curWvUrl)) continue
                        if (wvIdx > 1) {
                            trace.appendLine("Following DOM iframe in WebView: $curWvUrl")
                        }
                        val passUrls = runCatching {
                            WebViewStreamBridge.prepare(
                                context = ctx,
                                embedUrl = curWvUrl,
                                trace = trace,
                                blockedHosts = blockedHosts,
                                pageReferer = curWvRef
                            )
                        }.getOrDefault(emptyList())
                        passUrls.forEach { u ->
                            if (!allCollectedBridgeUrls.contains(u)) allCollectedBridgeUrls.add(u)
                        }
                        
                                                // === PARSE CAPTURED API RESPONSES ===
                        // === PARSE CAPTURED API RESPONSES (resolve.php + sources) ===
                        val apiResMap = WebViewStreamBridge.getCapturedApiResponses()
                        trace.appendLine("Captured API responses: ${apiResMap.size}")
                        apiResMap.forEach { (apiUrl, apiBody) ->
                            val visibleHead = apiBody.removePrefix("\uFEFF").trimStart().take(600).replace("\n", " ")
                            val nonBlankLines = apiBody.lineSequence().count { it.isNotBlank() }
                            val firstVisibleCode = apiBody.firstOrNull { !it.isWhitespace() }
                                ?.let { "U+" + it.code.toString(16).uppercase() } ?: "none"
                            trace.appendLine("API resp [${apiUrl.take(120)}] len=${apiBody.length}, nonBlankLines=$nonBlankLines, firstVisible=$firstVisibleCode: $visibleHead")
                            val tempStreams = mutableListOf<String>()
                            // Parse a whole JSON document or newline-delimited JSON records.
                            try {
                                val parsedRecords = parseApiJsonBody(apiBody, tempStreams)
                                trace.appendLine("  API JSON records parsed=$parsedRecords; candidates=${tempStreams.size}")
                            } catch (t: Throwable) {
                                trace.appendLine("  parse error: ${t.message}")
                            }
                            // Fallback: regex scan m3u8/mp4/mpd trong body (bất kể format)
                            val directUrlRegex = Regex(
                                "https?://[^\\s\"'<>\\\\]+?\\.(?:m3u8|mp4|mpd)(?:\\?[^\\s\"'<>\\\\]*)?",
                                RegexOption.IGNORE_CASE
                            )
                            directUrlRegex.findAll(apiBody).forEach { m ->
                                val u = m.value
                                if (!isSubtitleUrl(u) && !tempStreams.contains(u)) tempStreams.add(u)
                            }
                            // Cũng scan .txt (có thể là HLS encrypted) từ workers.dev
                            val txtUrlRegex = Regex(
                                "https://[a-z0-9-]+\\.workers\\.dev/[^\\s\"'<>\\\\]+?\\.txt(?:\\?[^\\s\"'<>\\\\]*)?",
                                RegexOption.IGNORE_CASE
                            )
                            txtUrlRegex.findAll(apiBody).forEach { m ->
                                val u = m.value
                                if (!tempStreams.contains(u)) tempStreams.add(u)
                            }
                            tempStreams.forEach { streamUrl ->
                                if (isLikelyMediaUrl(streamUrl) &&
                                    !isLikelyEmbedPageUrl(streamUrl) &&
                                    !discoveredStreams.contains(streamUrl)
                                ) {
                                    discoveredStreams += streamUrl
                                    trace.appendLine("  → Stream from API response: ${streamUrl.take(150)}")
                                }
                            }
                            // Parse subtitles
                            val subRegex = Regex(
                                "https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt|ass)(?:\\?[^\\s\"'<>\\\\]*)?",
                                RegexOption.IGNORE_CASE
                            )
                            subRegex.findAll(apiBody).forEach { m ->
                                discoveredSubtitles.putIfAbsent(m.value, "")
                            }
                        }
                        WebViewStreamBridge.getCapturedDomIframes().forEach { domIframe ->
                            if (!capturedIframes.contains(domIframe)) capturedIframes.add(domIframe)
                            if (!wvVisitedTargets.contains(domIframe) &&
                                wvQueue.none { it.first == domIframe } &&
                                !domIframe.contains("histats", true) &&
                                !domIframe.contains("google", true)
                            ) {
                                wvQueue.add(domIframe to curWvUrl)
                            }
                        }
                        WebViewStreamBridge.getCapturedSubtitles().forEach { subUrl ->
                            discoveredSubtitles.putIfAbsent(subUrl, "")
                        }
                        val hasDirectMediaInPass = passUrls.any { u ->
                            val cu = u.substringBefore('?').lowercase()
                            !isSubtitleUrl(u) &&
                                (cu.endsWith(".m3u8") || cu.endsWith(".mp4") || cu.endsWith(".mpd") ||
                                    u.contains("dash-mpd", true) || u.contains("/hls/", true) || u.contains("/m3u8", true))
                        }
                        if (hasDirectMediaInPass) break
                    }
                    val bridgeUrls = allCollectedBridgeUrls
                    val wvUa = WebViewStreamBridge.getLastUserAgent()
                    if (wvUa.isNotBlank()) {
                        interceptedHeaders["User-Agent"] = wvUa
                    }
                                        val bridgeApiHeaders = linkedMapOf<String, String>().apply {
                        if (!playerKey.isNullOrBlank()) put("x-player-key", playerKey!!)
                        putAll(WebViewStreamBridge.getCapturedApiHeaders())
                    }

                    // Use the ticket observed on the normal WebView request.
                    val resolvedMediaUrls = mutableListOf<String>()
                    if (discoveredStreams.isEmpty()) {
                        val xemTicket = bridgeApiHeaders.entries
                            .firstOrNull { it.key.equals("X-EM-Ticket", ignoreCase = true) }
                            ?.value
                        val resolveUrls = (bridgeUrls + capturedResources).filter {
                            it.contains("/v2/api/resolve.php", true)
                        }.distinct()
                        trace.appendLine("Fallback resolve.php: ticketCaptured=${!xemTicket.isNullOrBlank()}, targets=${resolveUrls.size}")
                        if (!xemTicket.isNullOrBlank() && resolveUrls.isNotEmpty()) {
                            val resolveHeaders = mapOf(
                                "X-EM-Ticket" to xemTicket,
                                "X-EM-Player" to "1",
                                "Origin" to "https://embdmstrplayer.com",
                                "Referer" to (bridgeUrls.firstOrNull { it.contains("/v2/") } ?: "https://embdmstrplayer.com/")
                            )
                            resolveUrls.take(3).forEach { resolveUrl ->
                                val probe = WebViewStreamBridge.fetchAsync(resolveUrl, extraHeaders = resolveHeaders)
                                val body = if (probe.bytes.isNotEmpty()) String(probe.bytes, Charsets.UTF_8) else ""
                                trace.appendLine("Resolve.php [${resolveUrl.substringBefore('?')}] -> HTTP ${probe.status}, len=${body.length}: ${body.take(400).replace("\\n", " ")}")
                                if (probe.status in 200..299 && body.isNotBlank()) {
                                    val tempStreams = mutableListOf<String>()
                                    try { parseApiJsonBody(body, tempStreams) } catch (err: Throwable) {
                                        trace.appendLine("Resolve.php JSON parse error: ${err.message}")
                                    }
                                    Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:m3u8|mp4|mpd)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
                                        .findAll(body).forEach { m -> if (!tempStreams.contains(m.value)) tempStreams.add(m.value) }
                                    Regex("https://[a-z0-9-]+\\.workers\\.dev/[^\\s\"'<>\\\\]+?\\.txt(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
                                        .findAll(body).forEach { m -> if (!tempStreams.contains(m.value)) tempStreams.add(m.value) }
                                    tempStreams.filter { isLikelyMediaUrl(it) }.forEach { mediaUrl ->
                                        if (!resolvedMediaUrls.contains(mediaUrl)) resolvedMediaUrls += mediaUrl
                                        trace.appendLine("Resolve.php returned media candidate: ${mediaUrl.take(160)}")
                                    }
                                }
                            }
                        }
                    }

                    // Đọc JSON của các endpoint /api/ hoặc /sources qua same-origin fetch
                    val extraStreamsFromBridge = resolvedMediaUrls.toMutableList()
                    val wvOrigin = Regex("https?://[^/]+").find(webViewTargetUrl)?.value.orEmpty()
                    val allBridgeApiTargets = (bridgeUrls.filter {
                        it.startsWith("$mainUrl/api/", ignoreCase = true) ||
                            (wvOrigin.isNotBlank() && it.startsWith("$wvOrigin/api/", ignoreCase = true)) ||
                            it.contains("/api/movie/", ignoreCase = true) ||
                            it.contains("/api/tv/", ignoreCase = true) ||
                            it.contains("/sources", ignoreCase = true)
                    } + apiQueue.filter { !visitedApi.contains(it) && bridgeApiHeaders.isNotEmpty() }).distinct().take(6)
                    allBridgeApiTargets.forEach { apiUrl ->
                        var targetApiUrl = apiUrl
                        var apiProbe = WebViewStreamBridge.fetchAsync(targetApiUrl, extraHeaders = bridgeApiHeaders)
                        var apiBody = if (apiProbe.bytes.isNotEmpty()) String(apiProbe.bytes, Charsets.UTF_8).replace("\\/", "/") else ""
                        val safeApiUrl = targetApiUrl.substringBefore('?').substringBefore('#')
                            .replace(Regex("/[A-Za-z0-9_-]{40,}"), "/<redacted-token>")
                        trace.appendLine(
                            "WebView API [$safeApiUrl] -> HTTP ${apiProbe.status} (ct=${apiProbe.contentType}, len=${apiProbe.bytes.size}, err=${apiProbe.error.orEmpty()}): ${apiBody.take(700).replace("\n", " ")}"
                        )
                        if ((apiProbe.status == 401 || apiProbe.status == 403) &&
                            (apiBody.contains("Demo key", true) || apiBody.contains("expired", true))
                        ) {
                            val failedK = getRawQueryParam(targetApiUrl, "apikey").orEmpty()
                            val refreshed = refreshCodeSpectersDemoKey(effectiveEmbedUrl, failedK, trace)
                            if (!refreshed.isNullOrBlank()) {
                                effectiveEmbedUrl = replaceQueryParam(effectiveEmbedUrl, "apikey", refreshed)
                                targetApiUrl = replaceQueryParam(targetApiUrl, "apikey", refreshed)
                                apiProbe = WebViewStreamBridge.fetchAsync(targetApiUrl, extraHeaders = bridgeApiHeaders)
                                apiBody = if (apiProbe.bytes.isNotEmpty()) String(apiProbe.bytes, Charsets.UTF_8).replace("\\/", "/") else ""
                                trace.appendLine("WebView API Retry [${targetApiUrl.removePrefix(mainUrl)}] -> HTTP ${apiProbe.status}: ${apiBody.take(700).replace("\n", " ")}")
                            }
                        }
                        if (apiBody.isNotBlank() && apiProbe.status in 200..299) {
                            val parsedApiStreams = mutableListOf<String>()
                            parseApiJsonBody(apiBody, parsedApiStreams)
                            parsedApiStreams.filter { isLikelyMediaUrl(it) }.forEach { mediaUrl ->
                                if (!extraStreamsFromBridge.contains(mediaUrl)) {
                                    extraStreamsFromBridge += mediaUrl
                                }
                            }
                        }
                    }

                    bridgeUrls.filter {
                         isLikelyMediaUrl(it) &&
                             !discoveredStreams.contains(it) &&
                             !extraStreamsFromBridge.contains(it)
                     }.forEach { extraUrl ->
                         extraStreamsFromBridge += extraUrl
                    }

                    val effectiveKey = bridgeApiHeaders["x-player-key"] ?: playerKey
                    extraStreamsFromBridge.forEachIndexed { idx, extraUrl ->
                        trace.appendLine("Extra stream from WebView/API: $extraUrl")
                        val label = "$name Mirror #${idx + 1}"
                        probeAndClassifyStream(
                            rawUrl = extraUrl,
                            baseLabel = label,
                            embedUrl = effectiveEmbedUrl,
                            capturedIframes = capturedIframes,
                            interceptedHeaders = interceptedHeaders,
                            effectiveKey = effectiveKey,
                            detectedHlsUrls = detectedHlsUrls,
                            capturedMpdBodies = capturedMpdBodies,
                            workingDirectCandidates = workingDirectCandidates,
                            failedCandidates = failedCandidates,
                            trace = trace
                        )
                    }

                    // Nếu vẫn chưa có direct HTTP 200, thử WebView Proxy trên các stream tìm được
                    if (workingDirectCandidates.isEmpty()) {
                        val proxyCandidates = (extraStreamsFromBridge + discoveredStreams).distinct()
                        for ((idx, candidateUrl) in proxyCandidates.withIndex()) {
                            val isBlocked = blockedHosts.any { bh -> candidateUrl.contains(bh, ignoreCase = true) }
                            if (isBlocked || candidateUrl.contains("tropascdn", true)) continue
                            val hdrsForCand = if (candidateUrl.startsWith(mainUrl, ignoreCase = true)) bridgeApiHeaders else emptyMap<String, String>()
                            val wvProbe = WebViewStreamBridge.fetchAsync(candidateUrl, extraHeaders = hdrsForCand)
                            val wvErrPart = if (!wvProbe.error.isNullOrBlank()) ", err=${wvProbe.error}" else ""
                            trace.appendLine(
                                "WebView fetch(stream) -> HTTP ${wvProbe.status} (srv=${wvProbe.server}, ct=${wvProbe.contentType}, len=${wvProbe.bytes.size}$wvErrPart)"
                            )
                            val wvBody = if (wvProbe.bytes.isNotEmpty()) String(wvProbe.bytes, Charsets.UTF_8) else ""
                            if (wvProbe.status in 200..299 && wvProbe.status != 204 &&
                                isPlayableMediaResponse(candidateUrl, wvProbe.contentType, wvBody)
                            ) {
                                val label = serverHints.getOrElse(idx) { "$name Server #${idx + 1}" }
                                workingProxyCandidates += Triple(candidateUrl, label, wvBody)
                                break
                            }
                        }
                    }
                }
            }

            // Ưu tiên phát các link HTTP 200 thành công; chỉ fallback link lỗi nếu không có link nào sống
            workingDirectCandidates.forEach { (streamUrl, label, refAndHdrs) ->
                val (workingReferer, workingHeaders) = refAndHdrs
                val cleanExtraHeaders = workingHeaders.filterKeys { !it.equals("Referer", ignoreCase = true) }
                val lowerUrl = streamUrl.substringBefore('?').lowercase()
                val hasM3u8 = streamUrl.contains(".m3u8", ignoreCase = true) || detectedHlsUrls.contains(streamUrl)
                val hasMp4 = lowerUrl.endsWith(".mp4")
                val hasMpd = lowerUrl.endsWith(".mpd") || capturedMpdBodies.containsKey(streamUrl)
    // URL không rõ loại: .txt, .php, workers.dev...
                val unknownType = !hasM3u8 && !hasMp4 && !hasMpd

                if (hasM3u8) {
                   emittedCount += emitM3u8WithQualities(
                   sourceLabel = label,
                   masterUrl = streamUrl,
                   refererUrl = workingReferer,
                   playbackHeaders = workingHeaders,
                   cleanExtraHeaders = cleanExtraHeaders,
                   callback = callback
                   )
                } else if (hasMpd) {
                   val mpdBody = capturedMpdBodies[streamUrl].orEmpty()
                   val mpdPointsToDeadCdn = mpdBody.contains("nextclickcdn", ignoreCase = true)
                   val needsCookieProxy = mpdPointsToDeadCdn || cleanExtraHeaders.containsKey("Cookie")
                   if (needsCookieProxy) {
                      emitDashProxyLink(label, streamUrl, workingHeaders, callback)
                      emittedCount++
                   if (!mpdPointsToDeadCdn) {
                      emitDashDirectLink(label, streamUrl, workingReferer, cleanExtraHeaders, callback)
                      emittedCount++
                   }
                   } else {
                      emitDashDirectLink(label, streamUrl, workingReferer, cleanExtraHeaders, callback)
                      emittedCount++
                   }
                } else if (unknownType) {
        // URL .txt / .php / workers.dev → có thể là HLS ẩn hoặc MP4 trực tiếp
        // Emit cả 2 loại để ExoPlayer tự thử
                    val hlsOk = try {
                        emitM3u8WithQualities(
                        sourceLabel = "$label [HLS]",
                        masterUrl = streamUrl,
                        refererUrl = workingReferer,
                        playbackHeaders = workingHeaders,
                        cleanExtraHeaders = cleanExtraHeaders,
                        callback = callback
                        )
                    } catch (_: Throwable) { 0 }
                        emittedCount += hlsOk

        // Emit MP4 fallback — ExoPlayer sẽ thử nếu HLS fail
                    try {
                        callback.invoke(
                        newExtractorLink(
                              source = label,
                              name = "$label [MP4 Fallback]",
                              url = streamUrl,
                             type = ExtractorLinkType.VIDEO
                         ) {
                         this.referer = workingReferer
                         this.headers = cleanExtraHeaders
                         this.quality = Qualities.Unknown.value
                         }
                       )
                       emittedCount++
                     } catch (_: Throwable) {}
                  } else {
        // MP4 hoặc loại khác
                      callback.invoke(
                      newExtractorLink(
                          source = label,
                          name = "$label [Direct]",
                          url = streamUrl,
                          type = if (hasMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                          ) {
                            this.referer = workingReferer
                            this.headers = cleanExtraHeaders
                            this.quality = Qualities.Unknown.value
                          }
                        )
                        emittedCount++
                  }
            }

            if (emittedCount == 0 && workingProxyCandidates.isNotEmpty()) {
                workingProxyCandidates.forEach { (streamUrl, label, playlistText) ->
                    val proxyBase = LocalHlsProxy.ensureStarted()
                    val proxyMasterUrl = "$proxyBase/proxy?u=${URLEncoder.encode(streamUrl, "UTF-8")}"
                    if (streamUrl.contains(".m3u8", ignoreCase = true) || playlistText.startsWith("#EXTM3U")) {
                        emittedCount += emitM3u8FromText(
                            sourceLabel = "$label [WV-Proxy]",
                            masterUrl = streamUrl,
                            proxyMasterUrl = proxyMasterUrl,
                            proxyBase = proxyBase,
                            playlistText = playlistText,
                            callback = callback
                        )
                    } else {
                        callback.invoke(
                            newExtractorLink(
                                source = "$label [WV-Proxy]",
                                name = "$label [WV-Proxy Direct]",
                                url = proxyMasterUrl,
                                type = if (streamUrl.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
                            ) {
                                this.referer = ""
                                this.quality = Qualities.Unknown.value
                            }
                        )
                        emittedCount++
                    }
                }
            }

            val fallbackPlayableCandidates = failedCandidates.filter { (candUrl, _, _) ->
                val cleanCandidate = candUrl.substringBefore('?').substringBefore('#').lowercase()
                val host = Regex("https?://([^/:?#]+)", RegexOption.IGNORE_CASE)
                    .find(candUrl)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
                val unverifiedWorkerText = host.endsWith(".workers.dev") && cleanCandidate.endsWith(".txt")
                !isLikelyEmbedPageUrl(candUrl) &&
                    !unverifiedWorkerText &&
                    !cleanCandidate.endsWith(".txt")
            }
            failedCandidates.filter { (candUrl, _, _) ->
                val cleanCandidate = candUrl.substringBefore('?').substringBefore('#').lowercase()
                val host = Regex("https?://([^/:?#]+)", RegexOption.IGNORE_CASE)
                    .find(candUrl)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
                host.endsWith(".workers.dev") && cleanCandidate.endsWith(".txt")
            }.forEach { (candUrl, _, _) ->
                trace.appendLine("Skipped unverified workers.dev text endpoint; not exposing it to ExoPlayer: ${candUrl.substringBefore('?').take(160)}")
            }
            if (emittedCount == 0 && fallbackPlayableCandidates.isNotEmpty()) {
                hasHttpFailure = true
                val (streamUrl, label, refAndHdrs) = fallbackPlayableCandidates[0]
                val (workingReferer, workingHeaders) = refAndHdrs
                val cleanExtraHeaders = workingHeaders.filterKeys { !it.equals("Referer", ignoreCase = true) }
                if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                    emittedCount += emitM3u8WithQualities(
                        sourceLabel = label,
                        masterUrl = streamUrl,
                        refererUrl = workingReferer,
                        playbackHeaders = workingHeaders,
                        cleanExtraHeaders = cleanExtraHeaders,
                        callback = callback
                    )
                } else {
                    callback.invoke(
                        newExtractorLink(
                            source = label,
                            name = "$label [Direct]",
                            url = streamUrl,
                            type = if (streamUrl.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = workingReferer
                            this.headers = cleanExtraHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    emittedCount++
                }
            }

            discoveredSubtitles.entries.forEachIndexed { idx, (subUrl, subLabel) ->
                val displayLabel = if (subLabel.isNotBlank()) "CodeSpecters [$subLabel]" else "CodeSpecters Sub #${idx + 1}"
                subtitleCallback.invoke(SubtitleFile(displayLabel, subUrl))
            }

            // 1) Web <track> & embedded VTT/SRT subtitle extraction
            doc.select("track[src], track[data-src]").forEach { track ->
                val subUrl = track.attr("src").ifBlank { track.attr("data-src") }
                val lang = track.attr("label").ifBlank { track.attr("srclang").ifBlank { "Web Sub" } }
                if (subUrl.isNotBlank()) {
                    subtitleCallback.invoke(SubtitleFile(lang, fixUrl(subUrl)))
                }
            }
            val subRegex = Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
            subRegex.findAll(normalizedHtml).map { it.value }.distinct().forEachIndexed { idx, subUrl ->
                subtitleCallback.invoke(SubtitleFile("Web Track #${idx + 1}", subUrl))
            }

            SubtitleApiBridge.fetchExternalSubtitles(
                tmdbOrImdbId = idForSubs,
                season = season,
                episode = episode,
                subtitleCallback = subtitleCallback,
                onError = { tag, err ->
                    trace.appendLine("Sub error [$tag]: ${err.message}")
                    copyErrorToClipboard(tag, err, effectiveEmbedUrl)
                }
            )

            trace.appendLine("Total emitted links: $emittedCount")
            copyLogToClipboard(
                tag = if (emittedCount == 0 || hasHttpFailure) "loadLinks_ERROR" else "loadLinks_OK",
                content = trace.toString(),
                // Confirm every copy; previously successful link extraction hid the toast.
                showToastNotice = true
            )

            emittedCount > 0
        } catch (t: Throwable) {
            trace.appendLine("Exception: ${t.message}")
            copyErrorToClipboard("loadLinks", t, trace.toString())
            throw ErrorLoadingException("CodeSpecters LoadLinks failed: ${t.message}")
        } finally {
            WebViewStreamBridge.cleanup()
        }
    }

    private suspend fun emitDashDirectLink(
        label: String,
        streamUrl: String,
        workingReferer: String,
        cleanExtraHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        callback.invoke(
            newExtractorLink(
                source = label,
                name = "$label [DASH Direct]",
                url = streamUrl,
                type = ExtractorLinkType.DASH
            ) {
                this.referer = workingReferer
                this.headers = cleanExtraHeaders
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private suspend fun emitDashProxyLink(
        label: String,
        streamUrl: String,
        workingHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val proxyMpdUrl = LocalHlsProxy.registerDashSession(streamUrl, workingHeaders)
        callback.invoke(
            newExtractorLink(
                source = "$label [Proxy]",
                name = "$label [DASH Proxy]",
                url = proxyMpdUrl,
                type = ExtractorLinkType.DASH
            ) {
                this.referer = ""
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private suspend fun probeAndClassifyStream(
        rawUrl: String,
        baseLabel: String,
        embedUrl: String,
        capturedIframes: List<String>,
        interceptedHeaders: Map<String, String>,
        effectiveKey: String?,
        detectedHlsUrls: MutableSet<String>,
        capturedMpdBodies: MutableMap<String, String>,
        workingDirectCandidates: MutableList<Triple<String, String, Pair<String, Map<String, String>>>>,
        failedCandidates: MutableList<Triple<String, String, Pair<String, Map<String, String>>>>,
        trace: StringBuilder
    ) {
        val expanded = expandDashBlobCandidate(rawUrl, trace)
        for ((candUrl, tagSuffix, candExtraHdrs) in expanded) {
            val label = if (tagSuffix.isNotBlank()) "$baseLabel ($tagSuffix)" else baseLabel
            val res = resolveWorkingPlaybackHeaders(
                streamUrl = candUrl,
                embedUrl = embedUrl,
                capturedIframes = capturedIframes,
                interceptedHeaders = interceptedHeaders,
                playerKey = effectiveKey,
                extraStreamHeaders = candExtraHdrs,
                detectedHlsUrls = detectedHlsUrls,
                capturedMpdBodies = capturedMpdBodies,
                trace = trace
            )
            if (res.third in 200..299) {
                workingDirectCandidates += Triple(candUrl, label, res.first to res.second)
                break
            } else {
                failedCandidates += Triple(candUrl, label, res.first to res.second)
            }
        }
    }

    private fun replaceQueryParam(url: String, key: String, newValue: String): String {
        val encoded = URLEncoder.encode(newValue, "UTF-8")
        val regex = Regex("([?&])${Regex.escape(key)}=[^&#]*")
        val match = regex.find(url)
        return if (match != null) {
            url.replaceRange(match.range, match.groupValues[1] + key + "=" + encoded)
        } else if (url.contains("?")) {
            "$url&$key=$encoded"
        } else {
            "$url?$key=$encoded"
        }
    }

    private fun isSubtitleUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return clean.endsWith(".vtt") || clean.endsWith(".srt") ||
            clean.endsWith(".ass") || clean.endsWith(".ssa") ||
            clean.endsWith(".sub") || clean.endsWith(".ttml") ||
            clean.contains("/vtt/") || clean.contains("/subtitle/") || clean.contains("/msubt/")
    }

    private fun isLikelyMediaUrl(url: String): Boolean {
        if (!url.startsWith("http", ignoreCase = true) || isSubtitleUrl(url)) return false

        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        val host = Regex("https?://([^/:?#]+)", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
        val trackerHosts = setOf(
            "yamaexchange.com", "usrpubtrck.com", "luugy.com",
            "histats.com", "llvpn.com"
        )
        if (trackerHosts.any { host == it || host.endsWith(".$it") }) return false

        if (clean.endsWith(".php") || clean.endsWith(".json") ||
            clean.endsWith(".html") || clean.endsWith(".js")
        ) return false

        val hasMediaExtension = Regex(
            "\\.(m3u8|mp4|mpd|m4v|webm|mkv)$",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(clean)
        val hasMediaPath = url.contains("dash-mpd", true) ||
            url.contains("/m3u8", true) ||
            url.contains("/hls/", true) ||
            url.contains("nextclickcdn", true) ||
            url.contains("hakunaymatata", true)
        val isWorkerPlaylist = host.endsWith(".workers.dev") && clean.endsWith(".txt")

        return hasMediaExtension || hasMediaPath || isWorkerPlaylist
    }

    private fun isPlayableMediaResponse(url: String, contentType: String, body: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        val type = contentType.substringBefore(';').trim().lowercase()
        val text = body.trimStart()

        if (type == "application/json" || type.endsWith("+json") ||
            type == "text/html" || text.startsWith("<!doctype html", true) ||
            text.startsWith("<html", true) || text.contains("<title>Just a moment", true)
        ) return false

        val isHls = type.contains("mpegurl") || text.startsWith("#EXTM3U", true)
        val isDash = type.contains("dash") || text.contains("<MPD", true)
        val isVideoMime = type.startsWith("video/")
        val isBinaryVideoFile = (
            clean.endsWith(".mp4") || clean.endsWith(".m4v") ||
                clean.endsWith(".webm") || clean.endsWith(".mkv")
            ) && (type == "application/octet-stream" || isVideoMime)
        // Generic workers.dev .txt content is not a playable stream by itself.
        // HLS/DASH signatures and real video MIME types are recognized above.

        return isHls || isDash || isVideoMime || isBinaryVideoFile
    }

    private fun isLikelyEmbedPageUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        if (clean.endsWith(".m3u8") || clean.endsWith(".mp4") || clean.endsWith(".mpd") ||
            clean.endsWith(".mkv") || clean.endsWith(".webm") ||
            url.contains("dash-mpd", true) || url.contains(".m3u8", true) ||
            url.contains("/hls/", true) || url.contains("/m3u8", true) ||
            url.contains("playlist", true) || url.contains("manifest", true)
        ) {
            return false
        }
        return url.contains("embedmaster", true) ||
            url.contains("embdmstrplayer", true) ||
            (!clean.contains("/api/") && Regex("/v[12]/[a-z0-9_-]{16,}/?$", RegexOption.IGNORE_CASE).containsMatchIn(clean)) ||
            clean.contains("/embed/") ||
            clean.contains("/movie/") ||
            clean.contains("/tv/") ||
            clean.contains("/e/") ||
            clean.contains("/v/") ||
            clean.contains("/watch/") ||
            clean.contains("/player")
    }

    private fun parseApiJsonNode(
    node: Any?,
    originRoot: String,
    targetStreams: MutableList<String>,
    existingStreams: List<String>,
    discoveredSubtitles: MutableMap<String, String>,
    inSubContext: Boolean = false
) {
    when (node) {
        is JSONArray -> {
            for (i in 0 until node.length()) {
                parseApiJsonNode(node.opt(i), originRoot, targetStreams, existingStreams, discoveredSubtitles, inSubContext)
            }
        }
        is JSONObject -> {
            val itemLabel = node.optString("label")
                .ifBlank { node.optString("lang") }
                .ifBlank { node.optString("language") }
                .ifBlank { node.optString("name") }
                .trim()
            val looksLikeSubObj = inSubContext ||
                node.has("srclang") || node.has("lang") || node.has("language") ||
                node.optString("kind").equals("captions", true) ||
                node.optString("kind").equals("subtitles", true)

            // MỞ RỘNG: thêm nhiều key phổ biến của VidNext/CodeSpecters API
            val urlKeys = listOf(
                "url", "file", "src", "hls", "stream", "master", "playlist",
                "link", "source", "video", "mp4", "m3u8", "mpd", "proxy",
                "direct", "embed", "stream_url", "file_url", "hls_url",
                "video_url", "play_url", "streamUrl", "fileUrl", "hlsUrl",
                "source_url", "srcUrl", "playbackUrl", "contentUrl"
            )
            urlKeys.forEach { key ->
                val rawVal = node.optString(key).trim()
                if (rawVal.isBlank() || rawVal == "null" || rawVal == "undefined") return@forEach

                // XỬ LÝ URL RELATIVE: nếu không bắt đầu bằng protocol, ghép với originRoot
                val absVal = when {
                    rawVal.startsWith("http://", true) || rawVal.startsWith("https://", true) -> rawVal
                    rawVal.startsWith("//") -> "https:$rawVal"
                    rawVal.startsWith("/") && (rawVal.length > 2) -> "${originRoot.trimEnd('/')}$rawVal"
                    rawVal.startsWith("data:") || rawVal.startsWith("javascript:") ||
                        rawVal.startsWith("#") || rawVal.startsWith("blob:") -> ""
                    // URL relative như "api/stream/..." hoặc "cdn/..." hoặc "stream/..."
                    rawVal.isNotBlank() && rawVal.contains("/") -> "${originRoot.trimEnd('/')}/$rawVal"
                    else -> ""
                }
                if (absVal.isBlank()) return@forEach

                val lowerPath = absVal.substringBefore('?').substringBefore('#').lowercase()
                val isAsset = lowerPath.endsWith(".jpg") || lowerPath.endsWith(".jpeg") ||
                    lowerPath.endsWith(".png") || lowerPath.endsWith(".webp") ||
                    lowerPath.endsWith(".svg") || lowerPath.endsWith(".gif") ||
                    lowerPath.endsWith(".css") || lowerPath.endsWith(".js") ||
                    lowerPath.endsWith(".ico") || lowerPath.endsWith(".woff") || lowerPath.endsWith(".woff2")
                if (isAsset) return@forEach

                if (isSubtitleUrl(absVal) ||
                    (looksLikeSubObj && !lowerPath.endsWith(".m3u8") && !lowerPath.endsWith(".mp4") && !lowerPath.endsWith(".mpd"))
                ) {
                    discoveredSubtitles.putIfAbsent(absVal, itemLabel)
                } else if (!absVal.contains("/subtitles", true) &&
                    !existingStreams.contains(absVal) && !targetStreams.contains(absVal)
                ) {
                    targetStreams += absVal
                    android.util.Log.d("CodeSpecters", "Parsed stream from key '$key': $absVal")
                }
            }

            val subContainerKeys = setOf("subtitles", "tracks", "captions", "subs")
            val keys = node.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val child = node.opt(k)
                if (child is JSONObject || child is JSONArray) {
                    val nextInSub = inSubContext || subContainerKeys.contains(k.lowercase())
                    parseApiJsonNode(child, originRoot, targetStreams, existingStreams, discoveredSubtitles, nextInSub)
                } else if (child is String && child.length in 8..2048 &&
                    (child.contains(".m3u8", true) || child.contains(".mp4", true) ||
                        child.contains(".mpd", true) || child.startsWith("/api/") ||
                        child.startsWith("http"))
                ) {
                    // XỬ LÝ TRƯỜNG HỢP: value của key bất kỳ là URL string (không nằm trong urlKeys)
                    val absVal = when {
                        child.startsWith("http://", true) || child.startsWith("https://", true) -> child
                        child.startsWith("//") -> "https:$child"
                        child.startsWith("/") -> "${originRoot.trimEnd('/')}$child"
                        child.contains("/") -> "${originRoot.trimEnd('/')}/$child"
                        else -> ""
                    }
                    if (absVal.isNotBlank() &&
                        !isSubtitleUrl(absVal) &&
                        !existingStreams.contains(absVal) &&
                        !targetStreams.contains(absVal) &&
                        (absVal.contains(".m3u8", true) ||
                            absVal.contains(".mp4", true) ||
                            absVal.contains(".mpd", true) ||
                            absVal.contains("/api/stream/", true) ||
                            absVal.contains("/stream/", true))
                    ) {
                        targetStreams += absVal
                        android.util.Log.d("CodeSpecters", "Parsed stream from arbitrary key '$k': $absVal")
                    }
                }
            }
        }
    }
}

    private suspend fun refreshCodeSpectersDemoKey(
        embedUrl: String,
        failedKey: String,
        trace: StringBuilder
    ): String? {
        val memCached = cachedDemoApiKey
        if (!memCached.isNullOrBlank() && memCached != failedKey) {
            trace.appendLine("DemoKey reuse cached: $memCached")
            return memCached
        }
        val demoRegex = Regex("DEMO_[A-Za-z0-9_-]{4,32}")
        val apiOrigin = Regex("https?://[^/]+").find(embedUrl)?.value ?: mainUrl.trimEnd('/')
        val refRoot = pageHeaders["Referer"]?.let { Regex("https?://[^/]+").find(it)?.value }
            ?: apiOrigin.replace("://api.", "://")

        val pageQueue = mutableListOf<String>()
        val visitedPages = linkedSetOf<String>()
        if (refRoot.isNotBlank() && refRoot != apiOrigin) {
            pageQueue += "$refRoot/"
        }
        pageQueue += "$apiOrigin/"
        if (refRoot.isNotBlank()) {
            pageQueue += "$refRoot/nexstream"
            pageQueue += "$refRoot/nexstream.html"
            pageQueue += "$refRoot/api"
            pageQueue += "$refRoot/docs"
        }

        val previewCandidatesForWv = mutableListOf<String>()
        var idx = 0
        while (idx < pageQueue.size && visitedPages.size < 8) {
            val pageUrl = pageQueue[idx++]
            if (!visitedPages.add(pageUrl)) continue
            val pageOrigin = Regex("https?://[^/]+").find(pageUrl)?.value ?: refRoot
            val res = runCatching {
                app.get(
                    url = pageUrl,
                    headers = mapOf(
                        "User-Agent" to mediaUserAgent,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Referer" to pageOrigin
                    ),
                    cookies = activeCookies,
                    timeout = 6L
                )
            }.getOrNull() ?: continue
            val body = res.text.replace("\\/", "/")
            trace.appendLine("DemoKey scan [$pageUrl] -> HTTP ${res.code}, len=${body.length}")

            demoRegex.findAll(body).map { it.value }.forEach { cand ->
                if (cand != failedKey) {
                    cachedDemoApiKey = cand
                    trace.appendLine("DemoKey refreshed via HTTP [$pageUrl]: $cand")
                    return cand
                }
            }

            if (res.code in 200..299 && body.isNotBlank()) {
                Regex("(?:href|src)\\s*=\\s*[\"']([^\"']+)[\"']|(?:fetch|axios|url)\\s*\\(?\\s*[\"'`]([^\"'`]*(?:demo|key|nexstream|embed)[^\"'`]*)[\"'`]", RegexOption.IGNORE_CASE)
                    .findAll(body)
                    .forEach { m ->
                        val rawLink = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
                        if (rawLink.isBlank()) return@forEach
                        if (rawLink.contains("nexstream", true) ||
                            rawLink.contains("stream", true) ||
                            rawLink.contains("demo", true) ||
                            rawLink.contains("/api", true) ||
                            rawLink.contains("docs", true)
                        ) {
                            val absLink = when {
                                rawLink.startsWith("http", true) -> rawLink
                                rawLink.startsWith("//") -> "https:$rawLink"
                                rawLink.startsWith("/") -> "$pageOrigin$rawLink"
                                else -> "$pageOrigin/$rawLink"
                            }
                            val lower = absLink.substringBefore('?').lowercase()
                            if (!lower.endsWith(".css") && !lower.endsWith(".png") && !lower.endsWith(".jpg") &&
                                !lower.endsWith(".svg") && !lower.endsWith(".ico") && !lower.endsWith(".woff2")
                            ) {
                                if (!visitedPages.contains(absLink) && !pageQueue.contains(absLink)) {
                                    if (lower.endsWith(".js") || absLink.contains("/api", true)) {
                                        pageQueue.add(idx, absLink)
                                    } else {
                                        pageQueue.add(absLink)
                                        if (!previewCandidatesForWv.contains(absLink)) {
                                            previewCandidatesForWv.add(absLink)
                                        }
                                    }
                                }
                            }
                        }
                    }
            }
        }

        val ctx = appContext
        if (ctx != null) {
            val wvTargets = (previewCandidatesForWv + listOfNotNull(
                refRoot.takeIf { it.isNotBlank() }?.let { "$it/nexstream" },
                refRoot.takeIf { it.isNotBlank() }?.let { "$it/" },
                "$apiOrigin/"
            )).distinct().take(3)
            for (target in wvTargets) {
                val wvKey = runCatching {
                    WebViewStreamBridge.discoverDemoKeyInWebView(ctx, target, failedKey, trace)
                }.getOrNull()
                if (!wvKey.isNullOrBlank() && wvKey != failedKey) {
                    cachedDemoApiKey = wvKey
                    trace.appendLine("DemoKey refreshed via WebView [$target]: $wvKey")
                    return wvKey
                }
            }
        }
        return null
    }

    private fun getRawQueryParam(url: String, key: String): String? {
        val q = url.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return null
        for (pair in q.split('&')) {
            val eqIdx = pair.indexOf('=')
            val k = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            if (k == key) {
                val v = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
                return runCatching { URLDecoder.decode(v.replace("+", "%2B"), "UTF-8") }.getOrDefault(v)
            }
        }
        return null
    }

    private fun expandDashBlobCandidate(
        rawUrl: String,
        trace: StringBuilder
    ): List<Triple<String, String, Map<String, String>>> {
        if (!rawUrl.contains("blob=", ignoreCase = true)) {
            return listOf(Triple(rawUrl, "", emptyMap<String, String>()))
        }
        val out = mutableListOf<Triple<String, String, Map<String, String>>>()
        runCatching {
            val blobRaw = getRawQueryParam(rawUrl, "blob").orEmpty().trim()
            if (blobRaw.isNotEmpty()) {
                var normB64 = blobRaw.replace('-', '+').replace('_', '/').replace("\\s+".toRegex(), "")
                while (normB64.length % 4 != 0) normB64 += "="
                val decodedJson = String(Base64.decode(normB64, Base64.DEFAULT), Charsets.UTF_8)
                val obj = JSONObject(decodedJson)
                val base = obj.optString("base").trim()
                val cookie = obj.optString("cookie").trim()
                val fileName = getRawQueryParam(rawUrl, "filename")?.trim()?.takeIf { it.isNotBlank() } ?: "index_web.mpd"
                if (base.startsWith("http", ignoreCase = true)) {
                    val normBase = if (base.endsWith("/")) base else "$base/"
                    val directUrl = "$normBase${fileName.trimStart('/')}"
                    val hdrs = if (cookie.isNotBlank()) mapOf("Cookie" to cookie) else emptyMap<String, String>()
                    trace.appendLine("Decoded dash-mpd blob -> $directUrl (cookieLen=${cookie.length})")
                    out += Triple(directUrl, "Direct CDN", hdrs)
                    if (!fileName.equals("index.mpd", ignoreCase = true)) {
                        out += Triple("${normBase}index.mpd", "Direct CDN Alt", hdrs)
                    }
                }
            }
        }.onFailure { err ->
            trace.appendLine("Decode dash-mpd blob error: ${err.message}")
        }
        out += Triple(rawUrl, "Proxy CDN", emptyMap<String, String>())
        return out
    }

    private suspend fun resolveWorkingPlaybackHeaders(
        streamUrl: String,
        embedUrl: String,
        capturedIframes: List<String>,
        interceptedHeaders: Map<String, String>,
        playerKey: String?,
        extraStreamHeaders: Map<String, String> = emptyMap<String, String>(),
        detectedHlsUrls: MutableSet<String>,
        capturedMpdBodies: MutableMap<String, String>? = null,
        trace: StringBuilder
    ): Triple<String, Map<String, String>, Int> {
        val candidates = mutableListOf<Pair<String, Map<String, String>>>()

        val interceptedRef = interceptedHeaders.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
        val interceptedOrigin = interceptedHeaders.entries
            .firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value.orEmpty()
        val interceptedUa = interceptedHeaders.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value ?: mediaUserAgent

        if (streamUrl.startsWith(mainUrl, ignoreCase = true)) {
            val sameOriginHdrs = linkedMapOf(
                "User-Agent" to mediaUserAgent,
                "Accept" to "*/*",
                "Referer" to embedUrl,
                "Origin" to mainUrl
            )
            if (!playerKey.isNullOrBlank()) {
                sameOriginHdrs["x-player-key"] = playerKey
            }
            candidates += embedUrl to sameOriginHdrs
        }

        if (extraStreamHeaders.isNotEmpty()) {
            candidates += "" to (mapOf("User-Agent" to interceptedUa, "Accept" to "*/*") + extraStreamHeaders)
            candidates += "$mainUrl/" to (mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to "$mainUrl/"
            ) + extraStreamHeaders)
            candidates += "$mainUrl/" to (mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl
            ) + extraStreamHeaders)
        }

        if (interceptedHeaders.isNotEmpty()) {
            val fullMap = linkedMapOf<String, String>()
            interceptedHeaders.forEach { (k, v) ->
                if (v.isNotBlank() && !k.equals("Accept", ignoreCase = true)) {
                    fullMap[k] = v
                }
            }
            fullMap["Accept"] = "*/*"
            fullMap["Sec-Fetch-Site"] = "cross-site"
            fullMap["Sec-Fetch-Mode"] = "cors"
            fullMap["Sec-Fetch-Dest"] = "empty"
            fullMap.putAll(extraStreamHeaders)
            candidates += interceptedRef to fullMap
        }
        if (interceptedRef.isNotBlank() || interceptedOrigin.isNotBlank()) {
            val map = linkedMapOf("User-Agent" to interceptedUa, "Accept" to "*/*")
            if (interceptedRef.isNotBlank()) map["Referer"] = interceptedRef
            if (interceptedOrigin.isNotBlank()) map["Origin"] = interceptedOrigin
            map.putAll(extraStreamHeaders)
            candidates += interceptedRef to map
        }

        capturedIframes.forEach { iframeUrl ->
            val iframeOrigin = Regex("https?://[^/]+").find(iframeUrl)?.value
            if (!iframeOrigin.isNullOrBlank()) {
                candidates += "$iframeOrigin/" to (mapOf(
                    "User-Agent" to interceptedUa,
                    "Accept" to "*/*",
                    "Referer" to "$iframeOrigin/",
                    "Origin" to iframeOrigin
                ) + extraStreamHeaders)
            }
        }

        val configuredRef = pageHeaders["Referer"].orEmpty().trim()
        val configuredOrigin = Regex("https?://[^/]+").find(configuredRef)?.value.orEmpty()
        if (configuredRef.isNotBlank() && configuredOrigin.isNotBlank() && configuredOrigin != mainUrl.trimEnd('/')) {
            candidates += configuredRef to (mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to configuredRef,
                "Origin" to configuredOrigin
            ) + extraStreamHeaders)
        }
        candidates += "$mainUrl/" to (mapOf(
            "User-Agent" to interceptedUa,
            "Accept" to "*/*",
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        ) + extraStreamHeaders)
        val streamOrigin = Regex("https?://[^/]+").find(streamUrl)?.value
        if (!streamOrigin.isNullOrBlank()) {
            candidates += "$streamOrigin/" to (mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to "$streamOrigin/",
                "Origin" to streamOrigin
            ) + extraStreamHeaders)
        }
        candidates += "" to (mapOf("User-Agent" to interceptedUa, "Accept" to "*/*") + extraStreamHeaders)

        val wvCookie = runCatching { CookieManager.getInstance().getCookie(streamUrl) }.getOrNull().orEmpty()
        if (wvCookie.isNotBlank()) {
            trace.appendLine("WebView Cookie for stream host: ${wvCookie.take(80)}")
        }

        val isMp4 = streamUrl.substringBefore('?').endsWith(".mp4", ignoreCase = true)
        val preflightTimeout = if (streamUrl.contains(".mpd", true) ||
            streamUrl.contains("nextclickcdn", true) ||
            streamUrl.contains("dash-mpd", true)
        ) 10L else 5L
        var lastCode = -1
        for ((ref, hdrs) in candidates.distinctBy {
            it.first + "|" + it.second["Origin"].orEmpty() + "|" + it.second.containsKey("Sec-Fetch-Site") + "|" + it.second["Cookie"].orEmpty()
        }) {
            val reqHdrs = linkedMapOf<String, String>()
            reqHdrs.putAll(hdrs)
            if (isMp4) reqHdrs["Range"] = "bytes=0-511"
            val mergedCookie = listOfNotNull(
                extraStreamHeaders["Cookie"]?.takeIf { it.isNotBlank() },
                wvCookie.takeIf { it.isNotBlank() }
            ).distinct().joinToString("; ")
            if (mergedCookie.isNotBlank()) reqHdrs["Cookie"] = mergedCookie
            var errMsg = ""
            val res = try {
                app.get(
                    url = streamUrl,
                    headers = reqHdrs,
                    cookies = if (reqHdrs.containsKey("Cookie")) emptyMap<String, String>() else activeCookies,
                    timeout = preflightTimeout
                )
            } catch (t: Throwable) {
                errMsg = "${t.javaClass.simpleName}: ${t.message}"
                null
            }
            val code = res?.code ?: -1
            lastCode = code
            val srv = res?.headers?.get("server") ?: res?.headers?.get("Server") ?: ""
            val ct = res?.headers?.get("content-type") ?: res?.headers?.get("Content-Type") ?: ""
            val errPart = if (errMsg.isNotBlank()) ", err=$errMsg" else ""
            trace.appendLine(
                "Preflight [ref=${ref.ifBlank { "none" }} | org=${hdrs["Origin"].orEmpty()} | sec=${hdrs.containsKey("Sec-Fetch-Site")} | ck=${reqHdrs.containsKey("Cookie")}] -> HTTP $code (srv=$srv, ct=$ct$errPart)"
            )
            if (code in 200..299) {
                val bodyText = res?.text.orEmpty()
                val playableResponse = code != 204 && code != 205 &&
                    isPlayableMediaResponse(streamUrl, ct, bodyText)
                if (!playableResponse) {
                    trace.appendLine("  HTTP response is not a verified media stream (ct=$ct, bodyLen=${bodyText.length}); skipping")
                    lastCode = 415
                } else {
                    if (ct.contains("mpegurl", ignoreCase = true) || bodyText.trimStart().startsWith("#EXTM3U")) {
                        detectedHlsUrls.add(streamUrl)
                    } else if (streamUrl.contains(".mpd", true) ||
                        ct.contains("dash", true) ||
                        bodyText.contains("<MPD", ignoreCase = true)
                    ) {
                        capturedMpdBodies?.put(streamUrl, bodyText)
                        trace.appendLine("  MPD head (${bodyText.length}B): ${bodyText.take(450).replace("\\n", " ")}")
                    }
                    val finalHdrs = if (mergedCookie.isNotBlank()) hdrs + ("Cookie" to mergedCookie) else hdrs
                    return Triple(ref, finalHdrs, code)
                }
            } else if (res != null && res.text.isNotBlank()) {
                trace.appendLine("  Err body: ${res.text.take(200).replace("\n", " ")}")
            }
        }
        val fallbackHeaders = linkedMapOf("User-Agent" to interceptedUa, "Accept" to "*/*")
        fallbackHeaders.putAll(extraStreamHeaders)
        if (interceptedOrigin.isNotBlank()) fallbackHeaders["Origin"] = interceptedOrigin
        val fallbackRef = interceptedRef.ifBlank {
            capturedIframes.firstOrNull()?.let { Regex("https?://[^/]+").find(it)?.value?.plus("/") } ?: "$mainUrl/"
        }
        return Triple(fallbackRef, fallbackHeaders, lastCode)
    }

    private suspend fun emitM3u8FromText(
        sourceLabel: String,
        masterUrl: String,
        proxyMasterUrl: String,
        proxyBase: String,
        playlistText: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var count = 0
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = "$sourceLabel (Auto)",
                url = proxyMasterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = ""
                this.quality = Qualities.Unknown.value
            }
        )
        count++

        if (!true) return count

        var pendingResHeight: Int? = null
        val baseDir = masterUrl.substringBeforeLast('/')
        val hostRoot = Regex("https?://[^/]+").find(masterUrl)?.value ?: ""
        playlistText.lines().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingResHeight = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            } else if (line.isNotEmpty() && !line.startsWith("#") && pendingResHeight != null) {
                val absVariant = when {
                    line.startsWith("http") -> line
                    line.startsWith("/") -> "$hostRoot$line"
                    else -> "$baseDir/$line"
                }
                val proxyVariantUrl = "$proxyBase/proxy?u=${URLEncoder.encode(absVariant, "UTF-8")}"
                val height = pendingResHeight!!
                val qualityVal = when {
                    height >= 2160 -> Qualities.P2160.value
                    height >= 1440 -> Qualities.P1440.value
                    height >= 1080 -> Qualities.P1080.value
                    height >= 720 -> Qualities.P720.value
                    height >= 480 -> Qualities.P480.value
                    height >= 360 -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                callback.invoke(
                    newExtractorLink(
                        source = sourceLabel,
                        name = "$sourceLabel ${height}p",
                        url = proxyVariantUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = ""
                        this.quality = qualityVal
                    }
                )
                count++
                pendingResHeight = null
            }
        }
        return count
    }

    private suspend fun emitM3u8WithQualities(
        sourceLabel: String,
        masterUrl: String,
        refererUrl: String,
        playbackHeaders: Map<String, String>,
        cleanExtraHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var count = 0
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = "$sourceLabel (Auto)",
                url = masterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = refererUrl
                this.headers = cleanExtraHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        count++

        if (!true) return count

        runCatching {
            val playlist = app.get(masterUrl, headers = playbackHeaders, cookies = activeCookies).text
            val lines = playlist.lines()
            var pendingResHeight: Int? = null
            val baseDir = masterUrl.substringBeforeLast('/')
            val hostRoot = Regex("https?://[^/]+").find(masterUrl)?.value ?: ""
            lines.forEach { rawLine ->
                val line = rawLine.trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val res = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    pendingResHeight = res
                } else if (line.isNotEmpty() && !line.startsWith("#") && pendingResHeight != null) {
                    val variantUrl = when {
                        line.startsWith("http") -> line
                        line.startsWith("/") -> "$hostRoot$line"
                        else -> "$baseDir/$line"
                    }
                    val height = pendingResHeight!!
                    val qualityVal = when {
                        height >= 2160 -> Qualities.P2160.value
                        height >= 1440 -> Qualities.P1440.value
                        height >= 1080 -> Qualities.P1080.value
                        height >= 720 -> Qualities.P720.value
                        height >= 480 -> Qualities.P480.value
                        height >= 360 -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }
                    callback.invoke(
                        newExtractorLink(
                            source = sourceLabel,
                            name = "$sourceLabel ${height}p",
                            url = variantUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = refererUrl
                            this.headers = cleanExtraHeaders
                            this.quality = qualityVal
                        }
                    )
                    count++
                    pendingResHeight = null
                }
            }
        }
        return count
    }

    companion object {
        private const val LOG_TAG = "CodeSpecters"

        @Volatile
        var appContext: Context? = null

        @Volatile
        private var cachedDemoApiKey: String? = null

        private val cachedBundleClues = ConcurrentHashMap<String, String>()
        private val cachedBundleKeys = ConcurrentHashMap<String, String>()
    }

    private fun copyLogToClipboard(tag: String, content: String, showToastNotice: Boolean = false) {
        val report = "[CS4 CodeSpecters] [$tag]\n$content"
        Log.d(LOG_TAG, report)
        val ctx = appContext
        if (ctx == null) {
            Log.e(LOG_TAG, "Clipboard copy skipped: appContext is null for [$tag]")
            return
        }
        Handler(Looper.getMainLooper()).post {
            try {
                val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (clipboard == null) {
                    Log.e(LOG_TAG, "Clipboard copy failed: ClipboardManager unavailable for [$tag]")
                    if (showToastNotice) {
                        Toast.makeText(ctx, "CS4: Không truy cập được Clipboard", Toast.LENGTH_LONG).show()
                    }
                    return@post
                }
                clipboard.setPrimaryClip(ClipData.newPlainText("CS4_Log", report))
                Log.i(LOG_TAG, "Clipboard copy completed: tag=$tag, chars=${report.length}")
                if (showToastNotice) {
                    Toast.makeText(ctx, "CS4: Đã copy log [$tag] vào Clipboard", Toast.LENGTH_LONG).show()
                }
            } catch (err: Throwable) {
                Log.e(LOG_TAG, "Clipboard copy failed for [$tag]", err)
                if (showToastNotice) {
                    Toast.makeText(ctx, "CS4: Copy log thất bại - xem Logcat", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun copyErrorToClipboard(tag: String, error: Throwable, extra: String = "") {
        val report = buildString {
            appendLine("${error.message ?: "Unknown error"}")
            if (extra.isNotBlank()) appendLine("Context: $extra")
            appendLine(error.stackTraceToString())
        }
        Log.e(LOG_TAG, "[$tag] $report")
        copyLogToClipboard(tag, report, showToastNotice = true)
    }
}
