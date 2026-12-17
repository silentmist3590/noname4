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
}

// Cấu hình mới cho Kotlin 2.0+ để thay thế cho jvmTarget cũ
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

dependencies {
    compileOnly("com.lagradost:cloudstream3:4.5.2") 
    implementation("org.jsoup:jsoup:1.18.1")
}
