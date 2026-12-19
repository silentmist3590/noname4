package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NxshaPlugin : Plugin() {
    override fun load(context: Context) {
        val appCtx = context.applicationContext
        NxshaLogger.init(appCtx)
        NxshaExtractor.appContext = appCtx
        registerMainAPI(NxshaProvider())
    }
}
