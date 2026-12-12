package com.lagradost.motphimss

import android.util.Log
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Helper class for bypassing Cloudflare protection
 */
object CloudflareHelper {

    /** Cloudflare headers */
    private val cloudflareHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 7.0; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    /** Get Cloudflare headers */
    fun getHeaders(): Map<String, String> = cloudflareHeaders

    /** Convert map to Headers using builder (modern OkHttp 4.x) */
    fun headersOf(map: Map<String, String>): Headers {
        val builder = Headers.Builder()
        for ((key, value) in map) {
            builder.add(key, value)
        }
        return builder.build()
    }

    /** Save cookies */
    @JvmStatic
    fun saveCookies(context: android.content.Context, cookies: String?) {
        if (cookies != null && cookies.isNotEmpty()) {
            context.getSharedPreferences("motphimss_prefs", android.content.Context.MODE_PRIVATE)
                .edit()
                .putString("cookies", cookies)
                .apply()
        }
    }

    /** Get saved cookies */
    @JvmStatic
    fun getCookies(context: android.content.Context): String? {
        return context.getSharedPreferences("motphimss_prefs", android.content.Context.MODE_PRIVATE)
            .getString("cookies", null)
    }

    /** Add referer */
    fun addRefererHeader(baseHeaders: MutableMap<String, String>, referer: String?) {
        if (referer != null && referer.isNotEmpty()) {
            baseHeaders["Referer"] = referer
        }
    }

    /** Add cookie */
    fun addCookieHeader(baseHeaders: MutableMap<String, String>, cookies: String?) {
        if (cookies != null && cookies.isNotEmpty()) {
            baseHeaders["Cookie"] = cookies
        }
    }

    /** Setup OkHttp with Cloudflare */
    @JvmStatic
    fun setupOkHttpWithCloudflare(okHttpClient: OkHttpClient.Builder): OkHttpClient.Builder {
        okHttpClient.addNetworkInterceptor { chain ->
            val request = chain.request()
            val headersMap = request.headers.toMap()
            val newRequest = request.newBuilder()
                .headers(headersOf(headersMap))
                .build()
            chain.proceed(newRequest)
        }
        return okHttpClient
    }
}
