import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import com.android.build.gradle.BaseExtension

buildscript {
    repositories {
        google()
        mavenCentral()
        // Kho chứa các công cụ và dependency của CloudStream
        maven("https://jitpack.io")
    }
    dependencies {
        classpath("com.android.tools.build:gradle:8.7.3")
        // Plugin Gradle chính thức của CloudStream, giúp build plugin
        classpath("com.github.recloudstream:gradle:-SNAPSHOT")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.1.0")
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// Các hàm tiện ích để cấu hình CloudStream và Android
fun Project.cloudstream(configuration: CloudstreamExtension.() -> Unit) =
    extensions.getByName<CloudstreamExtension>("cloudstream").configuration()

fun Project.android(configuration: BaseExtension.() -> Unit) =
    extensions.getByName<BaseExtension>("android").configuration()

subprojects {
    apply(plugin = "com.android.library")
    apply(plugin = "kotlin-android")
    apply(plugin = "com.lagradost.cloudstream3.gradle")

    cloudstream {
    language = "en"
    description = "Mephim - Phim mới, phim hay, xem vietsub"
    authors = listOf("silentmist3590 adaptation")
    version = 2
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    }

    android {
        // ⚠️ Thay đổi namespace cho khớp với package của plugin
        namespace = "com.lagradost"
        defaultConfig {
            minSdk = 21
            compileSdkVersion(33)
            targetSdk = 33
        }
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_1_8
            targetCompatibility = JavaVersion.VERSION_1_8
        }
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
            kotlinOptions {
                jvmTarget = "1.8"
                // Vô hiệu hóa một số kiểm tra không cần thiết
                freeCompilerArgs = freeCompilerArgs + "-Xno-call-assertions" +
                        "-Xno-param-assertions" +
                        "-Xno-receiver-assertions"
            }
        }
    }

    dependencies {
        val apk by configurations
        val implementation by configurations

        // Stub cho tất cả các class của CloudStream
        apk("com.lagradost:cloudstream3:pre-release")

        // Các dependency cần thiết khác
        implementation(kotlin("stdlib"))
        implementation("com.github.Blatzar:NiceHttp:0.4.13") // Thư viện HTTP
        implementation("org.jsoup:jsoup:1.18.1") // Phân tích HTML
        implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.17.2")
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.6.4")
        implementation("org.mozilla:rhino:1.7.14") // Chạy JavaScript (nếu cần)
    }
}
