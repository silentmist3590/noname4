plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "EmbedMaster (embedmaster.com / embedmaster.link) - Movies & TV Series with PlayerJS WebView sniffer, OpenSubtitles & SubDL"
    authors = listOf("TJ-Plugins")
    status = 1
    version = 10
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://embedmaster.com/assets/images/favicon-96x96.png"
}

dependencies {
    implementation("org.jsoup:jsoup:1.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
}
