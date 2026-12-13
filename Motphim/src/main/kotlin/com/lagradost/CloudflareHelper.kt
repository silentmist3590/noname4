package com.lagradost.motphimss

import android.content.Context

object CloudflareHelper {
    @Volatile
    var appContext: Context? = null

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    fun headersOf(referer: String): Map<String, String> {
        return mapOf(
            "User-Agent" to UA,
            "Referer" to referer,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
            "Connection" to "keep-alive",
            "Upgrade-Insecure-Requests" to "1"
        )
    }

    fun mediaHeaders(referer: String): Map<String, String> {
        return mapOf(
            "User-Agent" to UA,
            "Referer" to referer,
            "Origin" to referer,
            "Accept" to "*/*"
        )
    }

    fun cleanUrl(url: String): String {
        return url
            .replace("&amp;", "&")
            .replace("\\/", "/")
            .trim()
    }
}
