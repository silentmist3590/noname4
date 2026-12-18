plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "VidRift (vidrift.net) - Movies, TV & Anime with TMDB Catalog, Multiple Subtitles & Sniffer"
    authors = listOf("silentmist3590")
    status = 1
    version = 2
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://vidrift.net/assets/images/favicon-96x96.png"
}

dependencies {
    implementation("org.jsoup:jsoup:1.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
}
