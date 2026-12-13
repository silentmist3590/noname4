package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MotphimssPlugin : Plugin() {
    override fun load(context: Context) {
        CloudflareHelper.appContext = context.applicationContext
        registerMainAPI(MotphimssProvider())
    }
}
