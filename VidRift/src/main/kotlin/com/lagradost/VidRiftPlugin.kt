package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VidRiftPlugin : Plugin() {
    override fun load(context: Context) {
        VidRiftExtractor.appContext = context.applicationContext
        registerMainAPI(VidRiftProvider())
    }
}
