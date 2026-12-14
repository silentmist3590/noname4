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

// ===== CloudStream 扩展 =====
cloudstream {
    setRepo(System.getenv("GITHUB_REPOSITORY") ?: "silentmist3590/noname4")
    authors = listOf("silentmist3590")
    description = "Plugin Mê Phim Chill - Xem phim online Việt Nam"
    status = 1
    language = "vi"
    version = PLUGIN_VERSION

    // ✅ Dependencies PHẢI nằm bên trong cloudstream { }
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
}

// ===== Android 扩展 =====
android {
    namespace = "com.lagradost"

    defaultConfig {
        minSdk = 21
        // ✅ Sửa cảnh báo: dùng compileSdk thay cho compileSdkVersion(Int)
        compileSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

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
