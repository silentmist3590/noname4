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

// Cấu hình JVM Toolchain - đảm bảo cả Java và Kotlin dùng chung JDK 17
kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Cấu hình trực tiếp cho từng task Kotlin (phòng trường hợp bị root project ghi đè)
tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly("com.github.recloudstream:cloudstream:-SNAPSHOT")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
