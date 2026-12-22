package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NhdApiPlugin : Plugin() {
    override fun load(context: Context) {
        val appCtx = context.applicationContext
        PluginPrefs.init(appCtx)
        NhdApiLogger.init(appCtx)
        NhdApiExtractor.appContext = appCtx

        registerMainAPI(NhdApiProvider())
        registerExtractorAPI(NhdApiExtractor())

        // Hộp thoại cài đặt API key, Worker TMDB proxy, Referer/Token/Proxy thân thiện D-Pad Android TV
        openSettings = { ctx ->
            SettingsDialog.show(ctx)
        }

        NhdApiLogger.stage("LOAD_HOME", "Khởi tạo NhdApi v1 (repo=silentmist3590/noname4, LowRAM=true)")
    }
}
