plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "en"
    description = "Motphimss - Phim mới, phim hay, xem vietsub"
    authors = listOf("silentmist3590 adaptation")
    version = 14
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}

android {
    namespace = "com.example.cloudstream.plugin.motphimss"
    compileSdk = 35

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// === THÊM PHẦN NÀY ĐỂ FIX LỖI JVM TARGET ===
kotlin {
    // Cấu hình Kotlin dùng JDK 17 tương thích với Java compileOptions
    jvmToolchain(17)
    
    // Phương pháp dự phòng nếu jvmToolchain không được hỗ trợ
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}
// ==============================================

dependencies {
    compileOnly("com.github.recloudstream:cloudstream:-SNAPSHOT")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
