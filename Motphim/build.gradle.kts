import org.jetbrains.kotlin.gradle.dsl.JvmTarget

cloudstream {
    language = "vi"
    description = "Motphimss - Phim mới, phim hay, xem vietsub"
    authors = listOf("silentmist3590 adaptation")
    version = 7
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}

android {
    namespace = "com.lagradost.motphimss"
    compileSdk = 35

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

dependencies {
    compileOnly("com.github.recloudstream:cloudstream:pre-release")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
