package com.lagradost

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.*
import org.json.JSONArray

object NxshaSubtitles {
    suspend fun getExternalSubs(id: String, isTv: Boolean, s: Int?, e: Int?): List<SubtitleFile> = coroutineScope {
        val subs = mutableListOf<SubtitleFile>()
        val res = app.get("https://sub.wyzie.ru/search?id=$id").text
        val arr = JSONArray(res)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val lang = obj.getString("language")
            val url = obj.getString("url")
            subs.add(SubtitleFile(if (lang.contains("vi")) "Vietnamese" else "English", url))
        }
        subs.filter { it.lang == "Vietnamese" }.take(2).ifEmpty { subs.filter { it.lang == "English" }.take(2) }
    }
}
