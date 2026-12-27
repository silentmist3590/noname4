package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.network.WebViewResolver

/**
 * CloudflareHelper.kt
 * Quản lý cookie cf_clearance, headers, và bypass Cloudflare.
 * Tối ưu cho Android 7 / RAM 1GB - không lưu thừa bộ nhớ.
 */
object CloudflareHelper {

    private const val TAG = "CloudflareHelper"
    private const val MAX_COOKIE_SIZE = 8192

    var appContext: Context? = null

    @Volatile
    private var savedCookies: String? = null

    @Volatile
    private var cookieTimestamp: Long = 0L

    private val COOKIE_TTL = 30 * 60 * 1000L

    /**
     * Lấy cookie cf_clearance còn hiệu lực.
     * Trả về null nếu cookie hết hạn hoặc không hợp lệ.
     */
    fun getCookies(): String? {
        val now = System.currentTimeMillis()
        val cookie = savedCookies ?: return null

        if (now - cookieTimestamp > COOKIE_TTL) {
            savedCookies = null
            return null
        }

        return if (cookie.isNotBlank()
            && cookie.length < MAX_COOKIE_SIZE
            && cookie.contains("cf_clearance")
        ) {
            cookie
        } else {
            null
        }
    }

    /**
     * Lưu cookie từ kết quả WebView hoặc response.
     */
    fun saveCookies(cookies: String) {
        if (cookies.isNotBlank() && cookies.length < MAX_COOKIE_SIZE) {
            savedCookies = cookies
            cookieTimestamp = System.currentTimeMillis()
            Log.d(TAG, "Cookies saved, length=${cookies.length}")
        }
    }

    /**
     * Tạo headers chuẩn cho mọi request.
     * Tự động thêm Cookie nếu có.
     */
    fun headersOf(url: String): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 7.0; SM-J700M) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/120.0.0.0 Mobile Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Accept-Encoding" to "gzip, deflate",
            "Connection" to "keep-alive",
            "Referer" to url
        )

        getCookies()?.let { cookie ->
            headers["Cookie"] = cookie
        }

        return headers
    }

    /**
     * Phát hiện trang bị chặn bởi Cloudflare.
     */
    fun isBlockPage(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("cf-challenge") ||
                lower.contains("checking your browser") ||
                lower.contains("attention required") ||
                lower.contains("ddos-guard") ||
                lower.contains("just a moment") ||
                lower.contains("cf-browser-verification") ||
                lower.contains("enable javascript and cookies")
    }

    /**
     * Sử dụng WebView để vượt Cloudflare.
     * Tối ưu cho RAM 1GB - đóng WebView ngay sau khi lấy cookie.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun webViewFetch(url: String, referer: String): org.jsoup.nodes.Document? {
        return try {
            val resolvedUrl = WebViewResolver(
                regexes = listOf(
                    Regex("challenge"),
                    Regex("cf_l"),
                    Regex("cloudflare")
                )
            ).resolve(
                url,
                headers = headersOf(referer),
                timeout = 30000
            )

            val html = app.get(resolvedUrl.first(), timeout = 20).text

            if (!isBlockPage(html)) {
                org.jsoup.Jsoup.parse(html, resolvedUrl.first())
            } else {
                Log.w(TAG, "WebView still blocked for: $url")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "WebView fetch failed: ${e.message}")
            null
        }
    }

    /**
     * Xóa cache cookie (gọi khi cần reset).
     */
    fun clearCookies() {
        savedCookies = null
        cookieTimestamp = 0L
    }
}
