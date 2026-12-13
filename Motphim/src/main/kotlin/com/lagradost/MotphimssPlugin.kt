package com.lagradost.motphimss

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MotphimssPlugin : Plugin() {
    override fun load(context: Context) {
        val appContext = context.applicationContext

        CloudflareHelper.appContext = appContext
        VideoScraper.appContext = appContext
        SubtitleScraper.appContext = appContext

        registerMainAPI(MotphimssProvider())
    }
}
