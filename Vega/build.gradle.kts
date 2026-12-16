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
        // ✅ NÂNG CẤP LÊN JAVA 11 ĐỂ KHỚP VỚI THƯ VIỆN CLOUDSTREAM
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions {
        // ✅ NÂNG CẤP JVM TARGET LÊN 11 ĐỂ TRÁNH LỖI INLINE BYTECODE
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    // Không cần khai báo compileOnly cloudstream ở đây vì file gốc đã tự động thêm
    
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
