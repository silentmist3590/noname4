import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "vi"
    description = "Mê Phim Chill - Xem phim online Việt Nam"
    authors = listOf("silentmist3590")
    version = 1
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AsianDrama")

    // ✅ Đặt dependency bên trong khối cloudstream
    dependencies {
        val apk by configurations
        val implementation by configurations

        // Stub chính thức cho tất cả class CloudStream
        apk("com.lagradost:cloudstream3:pre-release")

        // Các dependency khác của bạn
        implementation("org.jsoup:jsoup:1.17.2")
        implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
        implementation("com.github.Blatzar:NiceHttp:0.4.13")
        implementation("org.mozilla:rhino:1.7.14")
    }
}

android {
    namespace = "com.lagradost"
    compileSdk = 35

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}
