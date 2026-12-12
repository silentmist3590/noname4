plugins {
    id("com.android.library") version "7.4.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.22"
}

android {
    namespace = "com.lagradost"
    compileSdk = 34

    defaultConfig {
        minSdk = 24 // Android 7.0 (Nougat) - tương thích Android TV 1GB RAM
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("androidx.core:core-ktx:1.12.0")

    // Thư viện cào dữ liệu HTML (bắt buộc cho plugin này)
    implementation("org.jsoup:jsoup:1.18.1")

    // Cloudstream 3 API - BỎ COMMENT và sửa phiên bản phù hợp với dự án của bạn:
    // implementation("com.lagradost:cloudstream3:4.5.2")
}
