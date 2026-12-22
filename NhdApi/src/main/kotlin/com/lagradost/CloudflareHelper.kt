package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.network.CloudflareKiller
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Mạng an toàn cho Android TV 7 (API 24) + Vượt Cloudflare:
 * - TLS 1.2/1.3 & IPv4-first giảm lỗi ExoPlayer 2001.
 * - Hỗ trợ proxy ngoài (HTTP/SOCKS5), Referer/Origin chuẩn (không dấu '/' cuối), Token Header.
 * - Không rò rỉ Cookie của site gốc sang CDN bên thứ 3 (như workers.dev).
 * - WebView fallback siêu nhẹ tự hủy RAM ngay sau khi giải xong challenge.
 */
object CloudflareHelper {
    val defaultUserAgent: String = "Mozilla/5.0 (Linux; Android 7.0; TV Box) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    val cfKiller by lazy { CloudflareKiller() }
    private val cookieStore = HashMap<String, String>()

    fun getCookies(host: String): String = synchronized(cookieStore) {
        cookieStore[host].orEmpty()
    }

    fun putCookie(host: String, cookie: String) {
        if (cookie.isBlank()) return
        synchronized(cookieStore) { cookieStore[host] = cookie }
    }

    fun normalizeOrigin(urlOrReferer: String): String {
        return runCatching {
            val u = URI(urlOrReferer)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else ""
        }.getOrDefault("")
    }

    fun buildHeaders(
        referer: String = PluginPrefs.customReferer,
        targetUrl: String = "",
        extra: Map<String, String> = emptyMap()
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = defaultUserAgent
        if (referer.isNotBlank()) {
            map["Referer"] = referer
            val origin = normalizeOrigin(referer)
            if (origin.isNotBlank()) map["Origin"] = origin
        }
        val token = PluginPrefs.customTokenHeader
        if (token.isNotBlank()) {
            if (token.contains(":")) {
                val idx = token.indexOf(":")
                map[token.substring(0, idx).trim()] = token.substring(idx + 1).trim()
            } else {
                map["Authorization"] = if (token.startsWith("Bearer ", ignoreCase = true)) token else "Bearer $token"
            }
        }

        // Chỉ gắn Cookie khi request cùng host với referer (tránh rò rỉ cookie sang CDN thứ 3 như workers.dev)
        val refHost = runCatching { URI(referer).host?.lowercase() }.getOrNull()
        val tgtHost = runCatching { URI(targetUrl).host?.lowercase() }.getOrNull()
        if (!refHost.isNullOrBlank() && (tgtHost.isNullOrBlank() || tgtHost == refHost || tgtHost.endsWith(".$refHost"))) {
            val saved = getCookies(refHost)
            if (saved.isNotBlank()) map["Cookie"] = saved
        }
        map.putAll(extra)
        return map
    }

    fun buildAndroid7SafeClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(NhdApiConfig.HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(NhdApiConfig.HTTP_TIMEOUT_SEC + 5L, TimeUnit.SECONDS)
            .writeTimeout(NhdApiConfig.HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
                }
            })

        val tlsSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3)
            .build()
        builder.connectionSpecs(listOf(tlsSpec, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))

        builder.addInterceptor(cfKiller)

        val proxyStr = PluginPrefs.externalProxyUrl
        if (proxyStr.isNotBlank()) {
            runCatching {
                val uri = URI(proxyStr)
                val type = if (uri.scheme?.startsWith("socks", ignoreCase = true) == true) Proxy.Type.SOCKS else Proxy.Type.HTTP
                val port = if (uri.port > 0) uri.port else 8080
                builder.proxy(Proxy(type, InetSocketAddress(uri.host, port)))
                NhdApiLogger.stage("BYPASS", "Kích hoạt proxy ngoài: ${uri.host}:$port")
            }
        }
        return builder.build()
    }

    val safeClient: OkHttpClient by lazy { buildAndroid7SafeClient() }

    fun looksLikeCloudflareChallenge(code: Int, body: String): Boolean {
        if (code == 403 || code == 503 || code == 429) return true
        val lower = body.take(4000).lowercase()
        return lower.contains("cf-browser-verification") ||
            lower.contains("just a moment...") ||
            lower.contains("challenge-platform") ||
            lower.contains("attention required! | cloudflare") ||
            lower.contains("cf-turnstile")
    }

    suspend fun getWithBypass(
        context: Context?,
        url: String,
        referer: String = PluginPrefs.customReferer,
        maxRetries: Int = 3
    ): Pair<Int, String> {
        val headers = buildHeaders(referer, url)
        var lastCode = 0
        var lastBody = ""

        for (attempt in 1..maxRetries) {
            try {
                val rb = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> rb.header(k, v) }
                safeClient.newCall(rb.build()).execute().use { resp ->
                    lastCode = resp.code
                    lastBody = resp.body?.string().orEmpty()
                    if (!looksLikeCloudflareChallenge(lastCode, lastBody) && lastCode in 200..299) {
                        return lastCode to lastBody
                    }
                    NhdApiLogger.stage("BYPASS", "Antibot/HTTP $lastCode attempt=$attempt url=$url")
                }
            } catch (e: Throwable) {
                NhdApiLogger.stage("BYPASS", "Lỗi mạng attempt=$attempt url=$url", e)
            }

            if (true && context != null && looksLikeCloudflareChallenge(lastCode, lastBody)) {
                val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
                val solved = solveViaLightweightWebView(context, url, referer)
                if (solved != null && host.isNotBlank()) {
                    putCookie(host.lowercase(), solved)
                    NhdApiLogger.stage("BYPASS", "WebView giải challenge OK cho $host")
                }
            }

            if (attempt < maxRetries) delay(900L * attempt)
        }
        return lastCode to lastBody
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun solveViaLightweightWebView(
        context: Context,
        targetUrl: String,
        referer: String
    ): String? = withTimeoutOrNull(NhdApiConfig.SNIFF_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            var webView: WebView? = null
            var finished = false

            fun cleanupAndResume(cookie: String?) {
                if (finished) return
                finished = true
                handler.post {
                    runCatching {
                        webView?.stopLoading()
                        webView?.loadUrl("about:blank")
                        webView?.clearHistory()
                        webView?.removeAllViews()
                        webView?.destroy()
                    }
                    webView = null
                }
                if (cont.isActive) cont.resume(cookie)
            }

            cont.invokeOnCancellation { cleanupAndResume(null) }

            handler.post {
                try {
                    val wv = WebView(context.applicationContext)
                    webView = wv
                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadsImagesAutomatically = false
                        blockNetworkImage = true
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        userAgentString = defaultUserAgent
                    }
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(wv, true)
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            val cookie = cm.getCookie(targetUrl).orEmpty()
                            if (cookie.contains("cf_clearance") || cookie.contains("__cf_bm") || cookie.length > 40) {
                                cleanupAndResume(cookie)
                            }
                        }
                    }
                    wv.loadUrl(targetUrl, if (referer.isNotBlank()) mapOf("Referer" to referer) else emptyMap())
                } catch (e: Throwable) {
                    NhdApiLogger.stage("ERROR", "WebView fallback lỗi", e)
                    cleanupAndResume(null)
                }
            }
        }
    }
}
