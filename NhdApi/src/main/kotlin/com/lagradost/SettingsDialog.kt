package com.lagradost

import android.app.AlertDialog
import android.content.Context
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Hộp thoại cài đặt thân thiện với remote D-Pad Android TV (ghi đè lên hằng số NhdApiConfig.kt).
 */
object SettingsDialog {
    fun show(context: Context) {
        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 28, 40, 28)
        }

        fun addField(label: String, initial: String, hint: String): EditText {
            container.addView(TextView(context).apply { text = label; setPadding(0, 14, 0, 4) })
            return EditText(context).apply { setText(initial); this.hint = hint; isSingleLine = true }
                .also { container.addView(it) }
        }

        val etBaseUrl = addField("Base URL (nhdapi.com)", PluginPrefs.baseUrl, "https://nhdapi.com")
        val etTmdbBase = addField("TMDB API Base (hỗ trợ Cloudflare Worker proxy)", PluginPrefs.tmdbApiBase, "https://api.themoviedb.org/3")
        val etTmdbKey = addField("TMDB API Key (v3)", PluginPrefs.tmdbApiKey, "Nhập TMDB API key")
        val etTmdbToken = addField("TMDB Read Token (v4, tùy chọn)", PluginPrefs.tmdbReadToken, "eyJ...")
        val etNhdKey = addField("NHDAPI Key (tùy chọn x-vyla-key)", PluginPrefs.nhdSubscriberKey, "Để trống (tự dùng chế độ không cần key)")
        val etWyzieKey = addField("Wyzie Sub API Key", PluginPrefs.wyzieApiKey, "để trống dùng Public")
        val etOpenSubKey = addField("OpenSubtitles v1 API Key", PluginPrefs.openSubApiKey, "Api-Key")
        val etOpenSubBearer = addField("OpenSubtitles Bearer Token (tùy chọn)", PluginPrefs.openSubBearerToken, "JWT token")
        val etSubdlKey = addField("SubDL API Key", PluginPrefs.subdlApiKey, "subdl key")
        val etReferer = addField("Custom Referer", PluginPrefs.customReferer, "https://nhdapi.com/")
        val etToken = addField("Custom Token Header", PluginPrefs.customTokenHeader, "Authorization: Bearer ...")
        val etProxy = addField("Proxy ngoài (http/socks5)", PluginPrefs.externalProxyUrl, "Để trống nếu không dùng")

        val cbLowRam = CheckBox(context).apply {
            text = "Tối ưu Android TV 7 (1GB RAM, ưu tiên 720p/1080p)"
            isChecked = PluginPrefs.lowRamTvMode
        }
        val cbAutoClip = CheckBox(context).apply {
            text = "Tự động copy clipboard log từng giai đoạn"
            isChecked = PluginPrefs.autoCopyClipboard
        }
        container.addView(cbLowRam)
        container.addView(cbAutoClip)
        scroll.addView(container)

        AlertDialog.Builder(context)
            .setTitle("Cài đặt NhdApi (noname4)")
            .setView(scroll)
            .setPositiveButton("Lưu") { _, _ ->
                PluginPrefs.baseUrl = etBaseUrl.text.toString()
                PluginPrefs.tmdbApiBase = etTmdbBase.text.toString()
                PluginPrefs.tmdbApiKey = etTmdbKey.text.toString()
                PluginPrefs.tmdbReadToken = etTmdbToken.text.toString()
                PluginPrefs.nhdSubscriberKey = etNhdKey.text.toString()
                PluginPrefs.wyzieApiKey = etWyzieKey.text.toString()
                PluginPrefs.openSubApiKey = etOpenSubKey.text.toString()
                PluginPrefs.openSubBearerToken = etOpenSubBearer.text.toString()
                PluginPrefs.subdlApiKey = etSubdlKey.text.toString()
                PluginPrefs.customReferer = etReferer.text.toString()
                PluginPrefs.customTokenHeader = etToken.text.toString()
                PluginPrefs.externalProxyUrl = etProxy.text.toString()
                PluginPrefs.lowRamTvMode = cbLowRam.isChecked
                PluginPrefs.autoCopyClipboard = cbAutoClip.isChecked
                NhdApiLogger.stage("LOAD_HOME", "Đã lưu cài đặt NhdApi")
            }
            .setNeutralButton("Copy Log") { _, _ ->
                NhdApiLogger.copyToClipboard("NhdApi manual log", showToast = true)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}
