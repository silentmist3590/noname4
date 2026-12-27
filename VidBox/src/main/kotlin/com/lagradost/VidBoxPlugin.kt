package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VidBoxPlugin : Plugin() {
    override fun load(context: Context) {
        val appCtx = context.applicationContext
        VidBoxLogger.init(appCtx)

        // Initialize bundled extractors used by VidBox server integrations.
        VidRiftExtractor.appContext = appCtx
        VidRiftSubtitleStore.init(appCtx)
        NxshaExtractor.appContext = appCtx
        NxshaLogger.init(appCtx)

        registerMainAPI(VidBoxProvider())
    }
}
