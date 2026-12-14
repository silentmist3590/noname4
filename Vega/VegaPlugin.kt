package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VegaPlugin : Plugin() {
    override fun load(context: Context) {
        // Đăng ký provider chính với CloudStream
        registerMainAPI(VegaProvider())
    }
}
