package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Phim4kPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Phim4kProvider(context))
    }
}
