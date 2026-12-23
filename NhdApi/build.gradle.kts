plugins {
    kotlin("android")
}

cloudstream {
    language = "vi"
    description = "NhdApi (https://nhdapi.com) - Phim lẻ, phim bộ với 9 hàng TMDB, nhiều server/chất lượng, proxy chống đổi đuôi, giải mã hash/passphrase và phụ đề Wyzie/OpenSubtitles/SubDL. Tối ưu Android TV 7 (1GB RAM)."
    authors = listOf("silentmist3590")
    status = 1
    version = 10
    tvTypes = listOf("Movie", "TvSeries", "Anime", "Others")
    iconUrl = "https://nhdapi.com/favicon.ico"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
