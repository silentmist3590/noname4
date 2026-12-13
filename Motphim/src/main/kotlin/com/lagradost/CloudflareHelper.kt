package com.lagradost

import okhttp3.Headers

object CloudflareHelper {

    @Volatile
    var appContext: android.content.Context? = null

    private val baseHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    fun headersOf(referer: String?): Map<String, String> {
        val headers = baseHeaders.toMutableMap()
        if (!referer.isNullOrBlank()) {
            headers["Referer"] = referer
        }
        val cookies = getCookies()
        if (!cookies.isNullOrBlank()) {
            headers["Cookie"] = cookies
        }
        return headers
    }

    fun headersOf(headers: Map<String, String>): Headers {
        val builder = Headers.Builder()
        headers.forEach { (k, v) -> builder.add(k, v) }
        return builder.build()
    }

    fun saveCookies(cookies: String?) {
        if (cookies.isNullOrBlank()) return
        val ctx = appContext ?: return
        ctx.getSharedPreferences("motphimss_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("cookies", cookies)
            .apply()
    }

    fun getCookies(): String? {
        val ctx = appContext ?: return null
        return ctx.getSharedPreferences("motphimss_prefs", android.content.Context.MODE_PRIVATE)
            .getString("cookies", null)
    }
}
