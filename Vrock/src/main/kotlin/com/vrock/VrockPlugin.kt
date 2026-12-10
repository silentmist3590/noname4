package com.vrock

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VrockPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VrockProvider())
    }
}
