import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    language = "en"
    description = "Watcha - Discover Movies & TV Shows with great stories"
    authors = listOf("silentmist3590")
    version = 1
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
}

android {
    namespace = "com.lagradost.watcha"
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

// ✅ Quan trọng: Ghi đè cấu hình từ file build.gradle.kts gốc của repo
// File gốc đang ép JVM 1.8, dòng này sẽ override nó thành JVM 11 cho module này
tasks.withType<KotlinCompile> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    // Không cần khai báo dependency CloudStream ở đây
    // vì file build.gradle.kts gốc đã tự động thêm "com.lagradost:cloudstream3:pre-release"
    
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
