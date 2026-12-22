package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logger chuẩn NxshaLogger của repo silentmist3590/noname4:
 * - Kèm thông tin thiết bị (Build.MODEL, Android API) để chẩn đoán Android TV 7 (1GB RAM).
 * - Bộ đệm giới hạn NhdApiConfig.MAX_LOG_LINES dòng tránh tràn RAM.
 * - Tự động copy clipboard từng giai đoạn (có throttle tránh lag TV).
 */
object NhdApiLogger {
    private const val TAG = "NhdApi"
    private val ENABLED_STAGES = setOf("LOAD_HOME", "LOAD_VIDEO", "BYPASS", "DECRYPT", "LOAD_LINK", "SUBTITLE", "ERROR")
    private val lines = ArrayList<String>(120)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var lastCopyAtMs = 0L

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    @Synchronized
    fun write(level: String, tag: String, msg: String, t: Throwable? = null) {
        val sb = StringBuilder()
        sb.append(timeFmt.format(Date()))
            .append(" [").append(level).append("][").append(tag).append("] ")
            .append(msg.replace("\n", " ").take(450))
        if (t != null) {
            sb.append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message?.take(220).orEmpty())
        }
        val line = sb.toString()
        if (lines.size >= NhdApiConfig.MAX_LOG_LINES) lines.removeAt(0)
        lines.add(line)
        if (level == "E") Log.e(TAG, line) else Log.d(TAG, line)
    }

    fun stage(stage: String, msg: String, t: Throwable? = null) {
        if (stage !in ENABLED_STAGES && stage != "ERROR") return
        val level = if (stage == "ERROR" || t != null) "E" else "I"
        write(level, stage, msg, t)
        if (PluginPrefs.autoCopyClipboard) {
            val now = System.currentTimeMillis()
            if (stage == "ERROR" || now - lastCopyAtMs > 700L) {
                lastCopyAtMs = now
                copyToClipboard("NhdApi [$stage]", showToast = (stage == "ERROR"))
            }
        }
    }

    fun i(tag: String, msg: String) = write("I", tag, msg)
    fun w(tag: String, msg: String) = write("W", tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t)

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    fun reportError(tag: String, msg: String, t: Throwable? = null) {
        e(tag, msg, t)
        copyToClipboard("NhdApi error: $msg", showToast = true)
    }

    fun copyToClipboard(label: String, showToast: Boolean = true) {
        val ctx = appCtx ?: return
        val header = "=== $label ===\n" +
            "Device: ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n"
        val text = header + dump()
        Handler(Looper.getMainLooper()).post {
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("NhdApi log", text))
                if (showToast) {
                    Toast.makeText(ctx, "Đã copy log NhdApi vào clipboard", Toast.LENGTH_SHORT).show()
                }
            } catch (ex: Exception) {
                Log.e(TAG, "Không copy được clipboard", ex)
            }
        }
    }
}
