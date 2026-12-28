plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "Watcha - Discover Movies & TV Shows"
    authors = listOf("silentmist3590")
    version = 4
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
