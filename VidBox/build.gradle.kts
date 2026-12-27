import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask
import org.gradle.api.tasks.Sync

plugins {
    kotlin("android")
}

cloudstream {
    language = "en"
    description = "VidBox (vidbox.ac) - Movies, TV, Anime and SubtitleCat subtitles"
    authors = listOf("silentmist3590")
    status = 1
    version = 10
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://vidbox.ac/favicon.ico"
}

dependencies {
    implementation(project(":VidRift"))
    implementation(project(":Nxsha"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

// compileDex only packages VidBox's own Kotlin output. Add the compiled classes
// from the two extractor modules explicitly; project dependencies alone do not
// place their bytecode inside this .cs3 archive. Use task paths because Gradle
// may not have registered dependency-project tasks when this script is evaluated.
val vidRiftClasses = project(":VidRift").layout.buildDirectory.dir("tmp/kotlin-classes/debug")
val nxshaClasses = project(":Nxsha").layout.buildDirectory.dir("tmp/kotlin-classes/debug")

val bundleVidBoxExtractors = tasks.register<Sync>("bundleVidBoxExtractors") {
    dependsOn(":VidRift:compileDebugKotlin", ":Nxsha:compileDebugKotlin")

    from(vidRiftClasses) {
        // Each .cs3 must have exactly one @CloudstreamPlugin entry point.
        exclude("**/VidRiftPlugin*.class")
    }
    from(nxshaClasses) {
        exclude("**/NxshaPlugin*.class")
    }

    into(layout.buildDirectory.dir("intermediates/vidbox-extractor-classes"))
}

tasks.named("compileDex", CompileDexTask::class.java) {
    dependsOn(bundleVidBoxExtractors)
    input.from(bundleVidBoxExtractors.map { it.destinationDir })
}
