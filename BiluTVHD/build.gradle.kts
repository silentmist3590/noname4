version = 1

cloudstream {
    language = "vi"
    description = "BiluTVHD - Phim HD Vietsub"
    authors = listOf("silentmist3590")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "AsianDrama", "Anime")
    iconUrl = "https://bilutvhd.net/wp-content/uploads/2023/01/logo.png"
}

// Bắt buộc cho CloudStream 4.5.2
android {
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
   kotlinOptions {
    jvmTarget = JvmTarget.JVM_11.toString()
}
}
