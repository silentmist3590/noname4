package com.lagradost // BẮT BUỘC CÓ DÒNG NÀY

import android.annotation.SuppressLint
// ... các import khác ...

object CloudflareHelper {
    // Nội dung code cũ của bạn
}
// Thay thế trong CloudflareHelper.kt
private var savedCookies: String? = null

fun getCookies(): String? {
    val ctx = savedCookies
    // Chỉ cache nếu cookie chứa cf_clearance và nhỏ hơn 8KB
    return if (!ctx.isNullOrBlank() && ctx.length < 8192 && ctx.contains("cf_clearance")) {
        ctx
    } else {
        null
    }
}
