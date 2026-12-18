pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
    plugins {
        id("com.android.application") version "8.13.2"
        id("org.jetbrains.kotlin.android") version "2.2.21"
        id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
    }
}
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "MCStatus"
include(":app")

// Unique build-file names so stray or mixed-up "build.gradle.kts" files are ignored.
rootProject.buildFileName = "root.gradle.kts"
project(":app").buildFileName = "app.gradle.kts"
