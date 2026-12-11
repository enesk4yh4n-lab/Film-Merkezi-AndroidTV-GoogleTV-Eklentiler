pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
    plugins {
        id("com.android.library") version "9.4.1"
        id("org.jetbrains.kotlin.android") version "2.4.10"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") { content { includeGroupByRegex("com\\.github\\.TeamNewPipe.*") } }
    }
}

rootProject.name = "FilmMerkeziAddons"
include(":standalone", ":pluginApi")
val sdkDirectory = providers.gradleProperty("pluginSdkDir").orNull
project(":pluginApi").projectDir = sdkDirectory?.let(::file) ?: file("../Android/android/pluginApi")
