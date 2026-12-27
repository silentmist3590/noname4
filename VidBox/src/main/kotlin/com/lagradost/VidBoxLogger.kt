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
 * Bounded playback diagnostics for VidBox.
 * A complete log is copied after each loadLinks attempt.
 */
object VidBoxLogger {
    private const val TAG = "VidBox"
    private const val MAX_LINES = 300
    private val lines = ArrayList<String>(MAX_LINES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    @Synchronized
    fun write(level: String, stage: String, message: String, error: Throwable? = null) {
        val row = buildString {
            append(timeFmt.format(Date()))
            append(" [").append(level).append("][")
            append(stage).append("] ")
            append(message.replace('\n', ' ').take(600))
            if (error != null) {
                append(" | ").append(error.javaClass.simpleName)
                append(": ").append(error.message.orEmpty().take(300))
            }
        }
        if (lines.size >= MAX_LINES) lines.removeAt(0)
        lines.add(row)
        when (level) {
            "E" -> Log.e(TAG, row, error)
            "W" -> Log.w(TAG, row, error)
            else -> Log.d(TAG, row)
        }
    }

    fun stage(stage: String, message: String, error: Throwable? = null) {
        val level = if (stage == "ERROR" || stage.endsWith("_ERROR") || error != null) "E" else "I"
        write(level, stage, message, error)
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    fun copyToClipboard(label: String) {
        val ctx = appContext
        if (ctx == null) {
            Log.e(TAG, "Clipboard logger chưa được khởi tạo")
            return
        }

        val payload = buildString {
            append("=== ").append(label).append(" ===\n")
            append("Plugin: VidBox v4\n")
            append("Device: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL)
            append(" | Android ").append(Build.VERSION.RELEASE)
            append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("========================================\n")
            append("=== VIDBOX TRACE ===\n")
            append(dump())
            append("\n\n=== NXSHA EXTRACTOR TRACE ===\n")
            append(runCatching { NxshaLogger.dump() }.getOrDefault("Nxsha logger chưa có dữ liệu"))
        }

        Handler(Looper.getMainLooper()).post {
            try {
                val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                manager.setPrimaryClip(ClipData.newPlainText("VidBox playback log", payload))
                Toast.makeText(ctx, "Đã copy log VidBox vào clipboard", Toast.LENGTH_SHORT).show()
            } catch (error: Exception) {
                Log.e(TAG, "Không copy được clipboard VidBox", error)
                Toast.makeText(ctx, "Không thể copy log VidBox", Toast.LENGTH_SHORT).show()
            }
        }
    }
}