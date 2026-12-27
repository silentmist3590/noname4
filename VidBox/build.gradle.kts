import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
import org.gradle.api.tasks.Sync
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "VidBox (vidbox.ac) - Movies, TV, Anime and SubtitleCat subtitles"
    authors = listOf("silentmist3590")
    status = 1
    version = 6
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://vidbox.ac/favicon.ico"
}

dependencies {
    implementation(project(":VidRift"))
    implementation(project(":Nxsha"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

// The CloudStream Gradle plugin's compileDex task only dexes this module's
// compileDebugKotlin output. Project dependencies are on the compile classpath,
// but their classes are not bundled automatically into the .cs3 archive.
// Bundle the extractor modules' compiled classes explicitly, while excluding
// their own @CloudstreamPlugin entry points so VidBox remains a single plugin.
val vidRiftKotlin = project(":VidRift").tasks.named("compileDebugKotlin", KotlinCompile::class.java)
val nxshaKotlin = project(":Nxsha").tasks.named("compileDebugKotlin", KotlinCompile::class.java)

val bundleVidBoxExtractors = tasks.register<Sync>("bundleVidBoxExtractors") {
    dependsOn(vidRiftKotlin, nxshaKotlin)

    from(vidRiftKotlin.map { it.destinationDirectory }) {
        exclude("**/VidRiftPlugin*.class")
    }
    from(nxshaKotlin.map { it.destinationDirectory }) {
        exclude("**/NxshaPlugin*.class")
    }

    into(layout.buildDirectory.dir("intermediates/vidbox-extractor-classes"))
}

tasks.named("compileDex", CompileDexTask::class.java) {
    dependsOn(bundleVidBoxExtractors)
    input.from(bundleVidBoxExtractors.map { it.destinationDir })
}
