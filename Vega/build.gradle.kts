import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "en"
    description = "Vega - Latest Bollywood, Hollywood Movies, Web Series & Dual Audio"
    authors = listOf("silentmist3590")
    version = 12
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}

android {
    namespace = "com.lagradost.vega"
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
    // ✅ ĐÃ SỬA: Sử dụng phiên bản cụ thể 4.5.2 để đảm bảo tương thích và tránh lỗi JitPack -SNAPSHOT
    compileOnly("com.github.recloudstream.cloudstream:library:4.5.2")
    
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
