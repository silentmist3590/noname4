package com.lagradost

import android.content.Context

/**
 * Scraper phụ trợ cho Motphimss.
 * Toàn bộ request chính đã chuyển vào MotphimssProvider để giảm RAM.
 * File này giữ lại để plugin load context và để mở rộng sau này.
 */
class VideoScraper {

    companion object {
        @Volatile
        var appContext: Context? = null

        const val BASE_URL = "https://motphimss.com"
    }

    data class VideoItem(
        val id: Int,
        val title: String,
        val thumbnail: String?,
        val quality: String = "HD",
        val category: String
    )

    data class VideoResult(
        val videos: List<VideoItem>,
        val count: Int,
        val hasNextPage: Boolean
    )

    data class StreamResult(
        val streamUrl: String?,
        val error: String?
    )
}
