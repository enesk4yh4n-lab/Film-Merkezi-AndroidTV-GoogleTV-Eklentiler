plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val adapterSource = rootProject.file("runtime/src/main/java")
val privateSupport = rootProject.file("runtime/src/standaloneSupport/kotlin")
val youtubeSupport = rootProject.file("runtime/src/youtubeSupport/kotlin")
val withYoutube = providers.gradleProperty("withYoutube").orNull == "true"
val generatedSources = layout.buildDirectory.dir("generated/standalone")

// Keep the legacy test source set working. Only the standalone artifact uses
// relocated helpers. The installed classes can never shadow APK internals.
val relocateSources by tasks.registering(Sync::class) {
    from(adapterSource)
    from(privateSupport)
    from(if (withYoutube) youtubeSupport else rootProject.file("runtime/src/noYoutubeSupport/kotlin"))
    into(generatedSources)
    filteringCharset = "UTF-8"
    val internalPackages = Regex("""\bapp\.filmmerkezi\.tv\b(?!\.pluginapi\b)""")
    filter { line: String -> internalPackages.replace(line, "app.filmmerkezi.addon.runtime") }
}

android {
    namespace = "app.filmmerkezi.addon.standalone"
    compileSdk = 37
    defaultConfig { minSdk = 23 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    sourceSets.named("main") { kotlin.srcDir(generatedSources) }
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
}
tasks.named("preBuild") { dependsOn(relocateSources) }

tasks.withType<Test>().configureEach {
    inputs.property("FM_SDK_REPLAY_ROOT", providers.environmentVariable("FM_SDK_REPLAY_ROOT").orElse(""))
    providers.environmentVariable("FM_SDK_REPLAY_ROOT").orNull?.let { inputs.file("$it/cases.json");inputs.dir("$it/bodies") }
}

val desugarImplementation by configurations.creating { isTransitive = false }
val desugarConfiguration by configurations.creating { isTransitive = false }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation(project(":pluginApi"))
    compileOnly(project(":pluginApi"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jsoup:jsoup:1.23.2")
    if (withYoutube) implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
    compileOnly("org.jspecify:jspecify:1.0.0")
    desugarImplementation("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    desugarConfiguration("com.android.tools:desugar_jdk_libs_configuration_nio:2.1.5")
}

tasks.register("standaloneRuntimePaths") {
    val classpath = configurations.named("debugRuntimeClasspath")
    doLast {
        val destination = layout.buildDirectory.file("standalone-runtime.txt").get().asFile
        destination.writeText(classpath.get().files.joinToString("\n") { it.absolutePath })
        val libraries = listOf(desugarImplementation.singleFile, desugarConfiguration.singleFile)
        layout.buildDirectory.file("standalone-desugar.txt").get().asFile
            .writeText(libraries.joinToString("\n") { it.absolutePath })
    }
}
