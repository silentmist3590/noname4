import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "BiluTVHD - Movies & TV Series"
    authors = listOf("silentmist3590")
    status = 1
    version = 1
    tvTypes = listOf("Movie", "TvSeries")
    // iconUrl = "..."
}

android {
    kotlinOptions {
        // Cú pháp cũ gây lỗi: jvmTarget = "1.8"
        // Hãy xóa dòng đó và sử dụng cú pháp dưới đây:
    }
}

// Cú pháp mới cho Kotlin 2.0+
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

dependencies {
    implementation("org.jsoup:jsoup:1.18.1")
}
