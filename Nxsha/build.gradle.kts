plugins {
    kotlin("android")
}

cloudstream {
    language = "vi"
    description = "Nxsha.space - Phim lẻ, phim bộ với danh mục TMDB, nhiều server, nhiều chất lượng và phụ đề Wyzie/OpenSubtitles/SubDL"
    authors = listOf("silentmist3590")
    status = 1
    version = 13
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://nxsha.space/LogoTextHigh.png"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
