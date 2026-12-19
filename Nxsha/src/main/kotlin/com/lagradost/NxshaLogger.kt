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

object NxshaLogger {
    private const val MAX_LINES = 400
    private const val TAG = "Nxsha"
    private val lines = ArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    @Synchronized
    fun write(level: String, tag: String, msg: String, t: Throwable? = null) {
        val sb = StringBuilder()
        sb.append(timeFmt.format(Date())).append(" [").append(level).append("][").append(tag).append("] ").append(msg)
        if (t != null) sb.append("\n").append(t.stackTraceToString())
        val line = sb.toString()
        if (lines.size >= MAX_LINES) lines.removeAt(0)
        lines.add(line)
        if (level == "E") Log.e(TAG, line) else Log.d(TAG, line)
    }

    fun i(tag: String, msg: String) = write("I", tag, msg)
    fun w(tag: String, msg: String) = write("W", tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t)

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    /** Ghi lỗi và tự động copy toàn bộ log vào clipboard */
    fun reportError(tag: String, msg: String, t: Throwable? = null) {
        e(tag, msg, t)
        copyToClipboard("Nxsha error: $msg")
    }

    fun copyToClipboard(label: String) {
        val ctx = appCtx ?: return
        val header = "=== $label ===\n" +
            "Device: ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n"
        val text = header + dump()
        Handler(Looper.getMainLooper()).post {
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Nxsha log", text))
                Toast.makeText(ctx, "Đã copy log lỗi Nxsha vào clipboard", Toast.LENGTH_SHORT).show()
            } catch (ex: Exception) {
                Log.e(TAG, "Không copy được clipboard", ex)
            }
        }
    }
}
