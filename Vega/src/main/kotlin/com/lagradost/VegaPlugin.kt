package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VegaPlugin : Plugin() {
    override fun load(context: Context) {
        CloudflareHelper.appContext = context.applicationContext
        // Bạn có thể điền API key tại đây nếu muốn
        // setKey("vega_opensub_key", "YOUR_API_KEY")
        registerMainAPI(VegaProvider())
    }
}
