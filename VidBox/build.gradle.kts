plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "VidBox (vidbox.ac) - Movies, TV, Anime and SubtitleCat subtitles"
    authors = listOf("silentmist3590")
    status = 1
    version = 3
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://vidbox.ac/favicon.ico"
}

dependencies {
    implementation(project(":VidRift"))
    implementation(project(":Nxsha"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
