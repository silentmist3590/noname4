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
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

// Thêm import JvmTarget để không bị unresolved reference
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

kotlin {
    compilerOptions {
        // Sử dụng .set() vì jvmTarget là Property<JvmTarget>, không phải String
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

dependencies {
    compileOnly("com.github.recloudstream:cloudstream:-SNAPSHOT")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
