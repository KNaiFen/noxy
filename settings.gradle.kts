pluginManagement {
    repositories {
        mavenLocal()
        mavenCentral()
        gradlePluginPortal()
        maven {
            url = uri("https://artifex.soh.gg/maven/m3t4f1v3/bp-voxy-packages/")
        }
        if (providers.gradleProperty("useRubyOnly").orNull.toBoolean().not()) {
            maven("https://maven.neoforged.net/releases/") { name = "NeoForged" }
            maven("https://maven.kikugie.dev/snapshots") { name = "KikuGie" }
            maven("https://maven.kikugie.dev/releases") { name = "KikuGie Releases" }
            maven("https://maven.parchmentmc.org") { name = "ParchmentMC" }
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("dev.kikugie.stonecutter") version "0.9.4"
}

stonecutter {
    // Configuration goes here
    create(rootProject) {
        fun match(version: String, vararg loaders: String) = loaders
            .forEach { version("$version-$it", version).buildscript = "build.$it.gradle.kts" }
        match("1.20.1", "forge")
        match("1.21.1", "neoforge")
        vcsVersion = "1.21.1-neoforge"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)

    repositories {
        mavenLocal()
        mavenCentral()
        if (providers.gradleProperty("useRubyOnly").orNull.toBoolean().not()) {
            maven("https://api.modrinth.com/maven") { name = "Modrinth" }
            maven("https://maven.shedaniel.me/") { name = "Shedaniel" }
            maven("https://maven.neoforged.net/releases/") { name = "NeoForged" }
            maven("https://maven.parchmentmc.org") { name = "ParchmentMC" }
        }
    }
}
