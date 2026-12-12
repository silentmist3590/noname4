package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class EmbedMasterPlugin : Plugin() {
    override fun load(context: Context) {
        EmbedMasterExtractor.appContext = context.applicationContext
        registerMainAPI(EmbedMasterProvider())
    }
}
