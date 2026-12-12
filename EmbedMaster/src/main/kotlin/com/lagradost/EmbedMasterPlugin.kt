package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class EmbedMasterPlugin : Plugin() {
    override fun load(context: Context) {
        // Lưu context vào Extractor để thực hiện copy clipboard
        EmbedMasterExtractor.appContext = context.applicationContext
        registerMainAPI(EmbedMasterProvider())
    }
}
