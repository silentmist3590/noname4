package com.lagradost

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VidRiftPlugin : Plugin() {
    override fun load(context: Context) {
        val appCtx = context.applicationContext ?: context
        VidRiftExtractor.appContext = appCtx
        VidRiftSubtitleStore.init(appCtx)
        registerMainAPI(VidRiftProvider())

        openSettings = { activityCtx ->
            showSubtitleSettingsDialog(activityCtx)
        }
    }

    private fun showSubtitleSettingsDialog(ctx: Context) {
        val prefs = ctx.getSharedPreferences(VidRiftSubtitleStore.PREFS_NAME, Context.MODE_PRIVATE)
        val currentSubdl = prefs.getString(VidRiftSubtitleStore.KEY_SUBDL_API, "") ?: ""
        val currentWyzie = prefs.getString(VidRiftSubtitleStore.KEY_WYZIE_API, "") ?: ""

        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        val infoView = TextView(ctx).apply {
            text = "Tự động nạp tối đa 02 phụ đề Tiếng Việt từ mỗi nguồn (hoặc 02 Tiếng Anh nếu không có Việt):\n" +
                "• OpenSubtitles: hoạt động miễn phí, không cần API Key.\n" +
                "• SubDL: lấy key miễn phí tại https://subdl.com/panel/api\n" +
                "• Wyzie Subs: lấy key miễn phí tại https://sub.wyzie.io/redeem"
            textSize = 13f
            setPadding(0, 0, 0, pad / 2)
        }

        val subdlLabel = TextView(ctx).apply {
            text = "SubDL API Key (tùy chọn):"
            textSize = 14f
        }
        val subdlInput = EditText(ctx).apply {
            hint = "Dán SubDL API Key tại đây..."
            setText(currentSubdl)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            isSingleLine = true
        }

        val wyzieLabel = TextView(ctx).apply {
            text = "Wyzie Subs API Key:"
            textSize = 14f
            setPadding(0, pad / 2, 0, 0)
        }
        val wyzieInput = EditText(ctx).apply {
            hint = "Dán Wyzie Subs API Key tại đây..."
            setText(currentWyzie)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            isSingleLine = true
        }

        container.addView(infoView)
        container.addView(subdlLabel)
        container.addView(subdlInput)
        container.addView(wyzieLabel)
        container.addView(wyzieInput)

        val scroll = ScrollView(ctx).apply { addView(container) }

        AlertDialog.Builder(ctx)
            .setTitle("Cài đặt phụ đề VidRift")
            .setView(scroll)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putString(VidRiftSubtitleStore.KEY_SUBDL_API, subdlInput.text.toString().trim())
                    .putString(VidRiftSubtitleStore.KEY_WYZIE_API, wyzieInput.text.toString().trim())
                    .apply()
                Toast.makeText(ctx, "Đã lưu API Key phụ đề", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}

object VidRiftSubtitleStore {
    const val PREFS_NAME = "vidrift_subtitle_prefs"
    const val KEY_SUBDL_API = "subdl_api_key"
    const val KEY_WYZIE_API = "wyzie_api_key"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun getAppContext(): Context? = appContext

    fun getSubdlApiKey(ctx: Context? = appContext): String {
        val target = ctx ?: appContext ?: return ""
        return runCatching {
            target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_SUBDL_API, "")?.trim() ?: ""
        }.getOrDefault("")
    }

    fun getWyzieApiKey(ctx: Context? = appContext): String {
        val target = ctx ?: appContext ?: return ""
        return runCatching {
            target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_WYZIE_API, "")?.trim() ?: ""
        }.getOrDefault("")
    }
}
