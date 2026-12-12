package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.app
import org.jsoup.Jsoup
import java.net.URL

/**
 * EmbedMaster Extractor - tương thích Cloudstream 4.5.2, tối ưu Android 7 / RAM 1GB.
 *
 * Cách hoạt động:
 * 1. Nhận data dạng "embedmaster:movie:<id>" hoặc "embedmaster:tv:<id>:<season>:<episode>"
 *    (EmbedMaster chấp nhận cả TMDB id lẫn IMDb id dạng ttxxxx - xem documentation).
 * 2. Tải phụ đề (tối đa 2 sub Việt, không có sub Việt thì lấy 2 sub Anh).
 * 3. Tải trang embed, quét toàn bộ HTML/JS tìm link .m3u8 / .mp4 thật
 *    (kể cả trong iframe lồng và file .js của player - PlayerJS thường giấu link ở đó).
 * 4. Nếu là master playlist .m3u8 -> parse #EXT-X-STREAM-INF để tách nhiều mức chất lượng
 *    (360p/480p/720p/1080p/2160p) và nhiều server, trả về từng ExtractorLink riêng.
 * 5. Không tìm thấy luồng nào -> copy log lỗi vào Clipboard + hiện Toast, đồng thời vẫn
 *    trả về link iframe như phương án cuối.
 *
 * Lưu ý đã sửa so với bản cũ:
 * - Không dùng CloudflareInterceptor (không tồn tại trong API này; app.get đã lo Cloudflare).
 * - Qualities.P1080 (không phải Qualities.1080p.value - cú pháp đó gây lỗi biên dịch).
 * - ExtractorLink dùng constructor cũ với quality dạng Int - đúng chữ ký API 4.5.2.
 */
class EmbedMasterExtractor {

    companion object {
        @Volatile
        var appContext: Context? = null

        const val EMBED_BASE = "https://embedmaster.link"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 7.0; Smart TV) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/108.0.0.0 Safari/537.36"
        private const val MAX_CANDIDATES = 4
        private const val MAX_LINKS = 10
    }

    suspend fun invoke(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val log = StringBuilder()
        try {
            log.appendLine("EmbedMaster loadLinks: $data")

            val parts = data.split(":")
            val type: String
            val id: String
            var season: String? = null
            var episode: String? = null
            if (parts.size >= 3 && parts[0] == "embedmaster") {
                type = parts[1]
                id = parts[2]
                season = parts.getOrNull(3)
                episode = parts.getOrNull(4)
            } else {
                // Định dạng cũ/lạ: coi toàn bộ data là id phim
                type = "movie"
                id = data
            }
            if (id.isBlank()) {
                copyLogToClipboard("EmbedMaster: data rỗng -> $data")
                return false
            }

            // 1) Phụ đề - lỗi phụ đề không được làm hỏng việc phát video
            try {
                EmbedMasterSubtitles.load(id, season, episode, subtitleCallback)
            } catch (e: Exception) {
                log.appendLine("Subtitles lỗi (bỏ qua): ${e.message}")
            }

            // 2) URL embed theo đúng tài liệu của EmbedMaster
            val embedUrl = if (type == "tv" && season != null && episode != null) {
                "$EMBED_BASE/tv/$id/$season/$episode"
            } else {
                "$EMBED_BASE/movie/$id"
            }
            val embedUrlFull = "$embedUrl?skin=onyx&welcome_page=off&autoplay=on"

            val headers = mapOf(
                "Referer" to "$EMBED_BASE/",
                "Origin" to EMBED_BASE,
                "User-Agent" to USER_AGENT
            )

            // 3) Quét tìm link stream thật trong HTML + iframe lồng + file JS của player
            val pageText = app.get(embedUrlFull, headers = headers, referer = "$EMBED_BASE/").text
            val candidates = LinkedHashSet<String>()
            candidates.addAll(findMediaUrls(pageText))
            collectFromNested(pageText, embedUrlFull, headers, candidates)

            log.appendLine("Tìm thấy ${candidates.size} ứng viên stream")

            // Ưu tiên master playlist trước, giới hạn số ứng viên để nhẹ RAM/mạng
            val sorted = candidates.sortedWith { a, b ->
                val am = if (a.contains("master", ignoreCase = true)) 0 else 1
                val bm = if (b.contains("master", ignoreCase = true)) 0 else 1
                am.compareTo(bm)
            }.take(MAX_CANDIDATES)

            var delivered = 0
            val seenUrls = HashSet<String>()

            fun emit(name: String, url: String, quality: Int, isM3u8: Boolean) {
                if (delivered >= MAX_LINKS || !seenUrls.add(url)) return
                callback(
                    ExtractorLink(
                        source = "EmbedMaster",
                        name = name,
                        url = url,
                        referer = embedUrlFull,
                        quality = quality,
                        isM3u8 = isM3u8,
                        headers = headers
                    )
                )
                delivered++
            }

            for (candidate in sorted) {
                val clean = candidate.replace("\\/", "/")
                val isMp4 = clean.substringBefore("?").endsWith(".mp4", ignoreCase = true)
                if (isMp4) {
                    emit("EmbedMaster MP4", clean, Qualities.Unknown, false)
                    continue
                }
                // .m3u8: thử bóc master playlist thành từng mức chất lượng
                val variants = try {
                    parsePlaylistVariants(clean, headers)
                } catch (e: Exception) {
                    log.appendLine("Đọc playlist lỗi $clean : ${e.message}")
                    emptyList()
                }
                if (variants.isEmpty()) {
                    emit("EmbedMaster", clean, Qualities.Unknown, true)
                } else {
                    for ((url, height) in variants) {
                        val qName = if (height != null) "${height}p" else "Auto"
                        emit("EmbedMaster $qName", url, qualityFromHeight(height), true)
                    }
                }
            }

            if (delivered > 0) {
                log.appendLine("Đã trả về $delivered luồng phát")
                return true
            }

            // 4) Không thấy luồng sống: copy log + trả iframe làm phương án cuối
            log.appendLine("Miss luồng từ $embedUrlFull")
            log.appendLine("Page length=${pageText.length}")
            copyLogToClipboard(log.toString())
            emit("EmbedMaster (Web)", embedUrlFull, Qualities.Unknown, false)
            return delivered > 0
        } catch (e: Exception) {
            log.appendLine("Lỗi nghiêm trọng: ${e.javaClass.simpleName}: ${e.message}")
            copyLogToClipboard(log.toString())
            return false
        }
    }

    /** Tải tối đa 2 iframe lồng + 3 file JS đầu tiên để quét link stream. */
    private suspend fun collectFromNested(
        pageText: String,
        baseUrl: String,
        headers: Map<String, String>,
        out: MutableSet<String>
    ) {
        try {
            val doc = Jsoup.parse(pageText, baseUrl)
            val iframeSrcs = doc.select("iframe[src]").mapNotNull {
                it.attr("abs:src").ifBlank { it.attr("src") }
            }.filter { !it.contains("embedmaster.link/movie/") && it.startsWith("http") }
                .distinct().take(2)

            for (src in iframeSrcs) {
                try {
                    val t = app.get(src, headers = headers, referer = baseUrl).text
                    out.addAll(findMediaUrls(t))
                } catch (_: Exception) { /* bỏ qua link phụ lỗi */ }
            }

            val scriptSrcs = doc.select("script[src]").mapNotNull {
                it.attr("abs:src").ifBlank { it.attr("src") }
            }.filter { it.startsWith("http") }.distinct().take(3)

            for (src in scriptSrcs) {
                try {
                    val t = app.get(src, headers = headers, referer = baseUrl).text
                    // Chỉ quét JS ngắn để tiết kiệm RAM; config PlayerJS thường nằm đầu file
                    out.addAll(findMediaUrls(t.take(600_000)))
                } catch (_: Exception) { /* bỏ qua */ }
            }
        } catch (_: Exception) { /* Jsoup lỗi thì vẫn còn kết quả regex ở trang chính */ }
    }

    /** Regex quét mọi URL .m3u8/.mp4 trong text (HTML lẫn JS), gồm cả dạng escape \/ và /. */
    private fun findMediaUrls(text: String): List<String> {
        val cleaned = text
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\u0026", "&")
            .replace("\\/", "/")
        val regex = Regex("""https?://[^\s"'<>\]]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\]]*)?""")
        return regex.findAll(cleaned).map {
            it.value.trimEnd(',', ')', ';', '"', '\'')
        }.filter { it.length > 12 }.toList()
    }

    /** Đọc master playlist, trả về (url từng mức chất lượng, chiều cao px). */
    private suspend fun parsePlaylistVariants(
        playlistUrl: String,
        headers: Map<String, String>
    ): List<Pair<String, Int?>> {
        val text = app.get(playlistUrl, headers = headers, referer = EMBED_BASE + "/").text
        if (!text.contains("#EXTM3U")) return emptyList()

        val result = mutableListOf<Pair<String, Int?>>()
        var pendingHeight: Int? = null
        val resRegex = Regex("""RESOLUTION=\d+x(\d+)""")

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingHeight = resRegex.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                val resolved = try {
                    URL(URL(playlistUrl), line).toString()
                } catch (_: Exception) {
                    line
                }
                result.add(resolved to pendingHeight)
                pendingHeight = null
            }
        }
        // Media playlist (không có variant) -> trả rỗng để caller phát cả playlist gốc
        return result
    }

    private fun qualityFromHeight(height: Int?): Int {
        return when {
            height == null -> Qualities.Unknown
            height >= 1800 -> Qualities.P2160
            height >= 800 -> Qualities.P1080
            height >= 600 -> Qualities.P720
            height >= 400 -> Qualities.P480
            height >= 270 -> Qualities.P360
            else -> Qualities.Unknown
        }
    }

    /** Tự động copy log lỗi vào Clipboard (chạy trên main thread) + hiện Toast. */
    private fun copyLogToClipboard(logText: String) {
        val ctx = appContext ?: return
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("EmbedMaster Error Log", logText))
                    Toast.makeText(ctx, "EmbedMaster: đã copy log lỗi vào clipboard", Toast.LENGTH_LONG).show()
                } catch (_: Exception) { /* thiết bị TV một số hãng chặn clipboard */ }
            }
        } catch (_: Exception) { /* bỏ qua */ }
    }
}
