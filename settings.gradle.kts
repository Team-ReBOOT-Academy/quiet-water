pluginManagement {
    val kotlinVersion: String by settings
    val ktorVersion: String by settings
    val foojayResolverVersion: String by settings
    val koverVersion: String by settings
    val mavenCentralUrl: String by settings
    val mavenCentralMirrorUrl: String by settings

    repositories {
        maven {
            url = uri(mavenCentralMirrorUrl)
        }
        maven {
            url = uri(mavenCentralUrl)
        }
        gradlePluginPortal()
    }

    plugins {
        kotlin("jvm") version kotlinVersion
        kotlin("plugin.serialization") version kotlinVersion
        id("io.ktor.plugin") version ktorVersion
        id("org.gradle.toolchains.foojay-resolver-convention") version foojayResolverVersion
        id("org.jetbrains.kotlinx.kover") version koverVersion
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention")
}

rootProject.name = "quiet-water"
