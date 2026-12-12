package com.example.cloudstream.plugin.motphimss

import com.cloudstream.app.util.Logger
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeOutException

/**
 * Helper class for bypassing Cloudflare protection
 * Used by all scrapers in the motphimss plugin
 */
object CloudflareHelper {

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 7.0; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    /** Get standard Cloudflare headers */
    fun getHeaders(extraHeaders: Map<String, String> = emptyMap()): Map<String, String> {
        return defaultHeaders + extraHeaders
    }

    /** Save cookies to SharedPreferences for later use */
    @JvmStatic
    fun saveCookies(context: Context, cookies: String) {
        context.getSharedPreferences("motphimss_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("cookies", cookies)
            .apply()
    }

    /** Get saved cookies */
    @JvmStatic
    fun getCookies(context: Context): String {
        return context.getSharedPreferences("motphimss_prefs", Context.MODE_PRIVATE)
            .getString("cookies", "")
    }

    /** Add referer header based on source page */
    fun addRefererHeader(baseHeaders: MutableMap<String, String>, referer: String) {
        baseHeaders["Referer"] = referer
    }

    /** Add cookie header if available */
    fun addCookieHeader(baseHeaders: MutableMap<String, String>, cookies: String?) {
        if (cookies?.isNotEmpty() == true) {
            baseHeaders["Cookie"] = cookies
        }
    }

    /** Bypass Cloudflare challenge for OkHttp client */
    @JvmStatic
    fun setupOkHttpWithCloudflare(okHttpClient: OkHttpClient.Builder): OkHttpClient.Builder {
        okHttpClient.addNetworkInterceptor { chain ->
            val request = chain.request()
            val newRequest = request.newBuilder()
                .headers(Headers.of(getHeaders()))
                .build()
            chain.proceed(newRequest)
        }
        return okHttpClient
    }
}

/**
 * Extension functions for OkHttp
 */
fun OkHttpClient.Builder.addCloudflareSupport() {
    this.addNetworkInterceptor { chain ->
        val request = chain.request()
        val newRequest = request.newBuilder()
            .headers(Headers.of(CloudflareHelper.getHeaders()))
            .build()
        chain.proceed(newRequest)
    }
}
