import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// ============================================================
// 📌 SỬA DÒNG NÀY MỖI LẦN PHÁT HÀNH VERSION MỚI
// ============================================================
// version = 1   ← tăng lên 2, 3... mỗi lần sửa plugin
// ============================================================

plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "vi"
    description = "Mê Phim Chill - Xem phim online Việt Nam"
    authors = listOf("silentmist3590")
    version = 3
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AsianDrama")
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

dependencies {
    // ✅ Dependency đúng: library của recloudstream
    compileOnly("com.github.recloudstream.cloudstream:library:-SNAPSHOT")

    // Các dependency khác của bạn giữ nguyên
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.github.Blatzar:NiceHttp:0.4.13")
    implementation("org.mozilla:rhino:1.7.14")
}
