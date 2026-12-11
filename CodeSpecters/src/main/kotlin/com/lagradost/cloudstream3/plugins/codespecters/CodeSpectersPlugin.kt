package com.lagradost.cloudstream3.plugins.codespecters

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CodeSpectersPlugin : Plugin() {
    override fun load(context: Context) {
        // Truyền context trực tiếp vào provider qua constructor
        registerMainAPI(CodeSpectersProvider(context.applicationContext))
    }
}
