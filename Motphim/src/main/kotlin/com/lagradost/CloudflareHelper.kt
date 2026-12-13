package com.lagradost

import android.content.Context
import okhttp3.Headers

object CloudflareHelper {

    @Volatile
    var appContext: Context? = null

    private const val UA =
        "Mozilla/5.0 (Linux; Android 7.0; Mobile) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val baseHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    fun headersOf(referer: String? = null): Map<String, String> {
        val map = baseHeaders.toMutableMap()
        if (!referer.isNullOrBlank()) map["Referer"] = referer
        val cookies = getCookies()
        if (!cookies.isNullOrBlank()) map["Cookie"] = cookies
        return map
    }

    fun headersOf(map: Map<String, String>): Headers {
        val builder = Headers.Builder()
        for ((k, v) in map) builder.add(k, v)
        return builder.build()
    }

    fun saveCookies(cookies: String?) {
        if (cookies.isNullOrBlank()) return
        val ctx = appContext ?: return
        ctx.getSharedPreferences("motphimss_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("cookies", cookies)
            .apply()
    }

    fun getCookies(): String? {
        val ctx = appContext ?: return null
        return ctx.getSharedPreferences("motphimss_prefs", Context.MODE_PRIVATE)
            .getString("cookies", null)
    }
}
