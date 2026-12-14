import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import com.android.build.gradle.BaseExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// ============================================================
// 📌 SỬA 2 DÒNG DƯỚI MỖI LẦN PHÁT HÀNH VERSION MỚI
// ============================================================
val PLUGIN_VERSION = 1              // ← Tăng 1, 2, 3... (versionCode)
val PLUGIN_VERSION_NAME = "1.0.0"   // ← Đổi 1.0.1, 1.1.0... (hiển thị)
// ============================================================

apply(plugin = "com.android.library")
apply(plugin = "org.jetbrains.kotlin.android")
apply(plugin = "com.lagradost.cloudstream3.gradle")

version = PLUGIN_VERSION_NAME

// ===== Metadata plugin hiển thị trong CloudStream =====
extensions.configure<CloudstreamExtension>("cloudstream") {
    setRepo(System.getenv("GITHUB_REPOSITORY") ?: "silentmist3590/noname4")
    authors = listOf("silentmist3590")          // ✅ Thuộc tính, không phải setAuthors()
    description = "Plugin Mê Phim Chill - Xem phim online Việt Nam"
    status = 1                                   // 1 = Working, 2 = Testing, 3 = Broken
    language = "vi"                              // ✅ Thuộc tính, không phải setLanguage()
    version = PLUGIN_VERSION
}

// ===== Cấu hình Android =====
extensions.configure<BaseExtension>("android") {
    namespace = "com.lagradost"   // khớp với package trong source
    defaultConfig {
        minSdk = 21
        compileSdkVersion(33)
        targetSdk = 33
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    // ✅ Chuyển từ kotlinOptions sang compilerOptions (Kotlin 2.0+)
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
            freeCompilerArgs.addAll(
                listOf(
                    "-Xno-call-assertions",
                    "-Xno-param-assertions",
                    "-Xno-receiver-assertions"
                )
            )
        }
    }
}

// ===== Dependencies =====
dependencies {
    val apk by configurations
    val implementation by configurations

    apk("com.lagradost:cloudstream3:pre-release")

    implementation(kotlin("stdlib"))
    implementation("com.github.Blatzar:NiceHttp:0.4.13")
    implementation("org.jsoup:jsoup:1.18.1")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.17.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.6.4")
    implementation("org.mozilla:rhino:1.7.14")
}
