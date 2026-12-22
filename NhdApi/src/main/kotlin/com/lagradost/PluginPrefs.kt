package com.lagradost

import android.content.Context
import android.content.SharedPreferences

/**
 * Đọc cài đặt từ SharedPreferences; nếu bỏ trống thì fallback về hằng số trong NhdApiConfig.kt.
 */
object PluginPrefs {
    private const val PREF_NAME = "cs_noname4_nhdapi_prefs"
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        }
    }

    var baseUrl: String
        get() = prefs?.getString("base_url", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.SITE
        set(value) { prefs?.edit()?.putString("base_url", value.trim().trimEnd('/'))?.apply() }

    var tmdbApiBase: String
        get() = prefs?.getString("tmdb_api_base", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.TMDB_API
        set(value) { prefs?.edit()?.putString("tmdb_api_base", value.trim().trimEnd('/'))?.apply() }

    var tmdbApiKey: String
        get() = prefs?.getString("tmdb_api_key", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.TMDB_KEY
        set(value) { prefs?.edit()?.putString("tmdb_api_key", value.trim())?.apply() }

    var tmdbReadToken: String
        get() = prefs?.getString("tmdb_read_token", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.TMDB_READ_TOKEN
        set(value) { prefs?.edit()?.putString("tmdb_read_token", value.trim())?.apply() }

    var nhdSubscriberKey: String
        get() = prefs?.getString("nhd_sub_key", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.NHD_SUBSCRIBER_KEY
        set(value) { prefs?.edit()?.putString("nhd_sub_key", value.trim())?.apply() }

    var wyzieApiKey: String
        get() = prefs?.getString("wyzie_api_key", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.WYZIE_API_KEY
        set(value) { prefs?.edit()?.putString("wyzie_api_key", value.trim())?.apply() }

    var openSubApiKey: String
        get() = prefs?.getString("opensub_api_key", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.OPENSUBTITLES_API_KEY
        set(value) { prefs?.edit()?.putString("opensub_api_key", value.trim())?.apply() }

    var openSubBearerToken: String
        get() = prefs?.getString("opensub_bearer", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.OPENSUBTITLES_BEARER_TOKEN
        set(value) { prefs?.edit()?.putString("opensub_bearer", value.trim())?.apply() }

    var subdlApiKey: String
        get() = prefs?.getString("subdl_api_key", null).takeUnless { it.isNullOrBlank() } ?: NhdApiConfig.SUBDL_API_KEY
        set(value) { prefs?.edit()?.putString("subdl_api_key", value.trim())?.apply() }

    var customReferer: String
        get() = prefs?.getString("custom_referer", null).takeUnless { it.isNullOrBlank() } ?: "https://nhdapi.com/"
        set(value) { prefs?.edit()?.putString("custom_referer", value.trim())?.apply() }

    var customTokenHeader: String
        get() = prefs?.getString("custom_token", null).takeUnless { it.isNullOrBlank() } ?: ""
        set(value) { prefs?.edit()?.putString("custom_token", value.trim())?.apply() }

    var externalProxyUrl: String
        get() = prefs?.getString("proxy_url", null).takeUnless { it.isNullOrBlank() } ?: ""
        set(value) { prefs?.edit()?.putString("proxy_url", value.trim())?.apply() }

    var autoCopyClipboard: Boolean
        get() = prefs?.getBoolean("auto_clipboard", true) ?: true
        set(value) { prefs?.edit()?.putBoolean("auto_clipboard", value)?.apply() }

    var lowRamTvMode: Boolean
        get() = prefs?.getBoolean("low_ram_tv", true) ?: true
        set(value) { prefs?.edit()?.putBoolean("low_ram_tv", value)?.apply() }
}
