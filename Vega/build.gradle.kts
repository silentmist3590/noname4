import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "en"
    description = "Vega - Latest Bollywood, Hollywood Movies, Web Series & Dual Audio"
    authors = listOf("silentmist3590")
    version = 21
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
        // ✅ Ép buộc Java sử dụng JVM 11
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions {
        // ✅ Ép buộc Kotlin sử dụng JVM 11
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

// ✅ Ghi đè cấu hình từ file build.gradle.kts gốc để đảm bảo không bị xung đột
tasks.withType<KotlinCompile> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    // Không cần khai báo cloudstream ở đây vì file gốc đã tự động thêm
    
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
