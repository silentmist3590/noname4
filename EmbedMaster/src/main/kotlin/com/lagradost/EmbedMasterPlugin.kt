package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class EmbedMasterPlugin : Plugin() {
    override fun load(context: Context) {
        // Lưu applicationContext để Extractor có thể copy log lỗi vào Clipboard.
        // (Thuộc tính appContext tự động không tồn tại trong API 4.5.2 nên phải dùng context này.)
        EmbedMasterExtractor.appContext = context.applicationContext
        registerMainAPI(EmbedMasterProvider())
    }
}
