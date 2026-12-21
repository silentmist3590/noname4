cloudstream {
    language = "vi"
    description = "Phim4k - Phim mới, phim hay, xem vietsub"
    authors = listOf("silentmist3590 adaptation")
    version = 2
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}

android {
    namespace = "com.lagradost.phim4k"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
