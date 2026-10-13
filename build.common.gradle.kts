import me.cortex.voxy.gradle.prop
import dev.kikugie.stonecutter.build.StonecutterBuildExtension
import org.gradle.api.plugins.BasePluginExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

val modVersion = prop("mod.version", "mod_version")
val minecraftVersion = prop("deps.minecraft", "minecraft_version")
val modId = prop("mod.id", "archives_base_name")
val modName = prop("mod.name", "mod_name")

extra["modVersion"] = modVersion
extra["minecraftVersion"] = minecraftVersion
extra["modId"] = modId
extra["modName"] = modName
extra["rocksdbVersion"] = prop("rocksdbVersion")
extra["lz4Version"] = prop("lz4Version")
val nativePlatform = providers.gradleProperty("nativePlatform").orElse("windows").get()
extra["nativeClassifier"] = when (nativePlatform) {
    "windows" -> "natives-windows"
    "linux" -> "natives-linux"
    "macos-arm64" -> "natives-macos-arm64"
    else -> throw GradleException("Unknown nativePlatform '$nativePlatform'; use windows, linux or macos-arm64")
}
extra["additionalVersions"] = providers.gradleProperty("publish.additionalVersions").orNull
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?: emptyList<String>()
extra["publishModrinth"] = providers.gradleProperty("publish.modrinth").orNull
extra["publishCurseforge"] = providers.gradleProperty("publish.curseforge").orNull

val loaderName = (extra.properties["loaderName"] as? String)?.takeIf { it.isNotBlank() } ?: "shared"
val loaderDisplayName = (extra.properties["loaderDisplayName"] as? String)?.takeIf { it.isNotBlank() } ?: loaderName
val archiveTaskName = (extra.properties["archiveTaskName"] as? String)?.takeIf { it.isNotBlank() } ?: "jar"
val sourceJavaDir = extra.properties["sourceJavaDir"] as? String
val additionalSourceJavaDirs = (extra.properties["additionalSourceJavaDirs"] as? List<*>)
    ?.filterIsInstance<String>()
    ?: emptyList()
val publishModrinth = extra.properties["publishModrinth"] as? String
val publishCurseforge = extra.properties["publishCurseforge"] as? String
val additionalVersions = emptyList<String>()
val stonecutterLoaderName = if (loaderName == "legacyforge") "forge" else loaderName

apply(plugin = "dev.kikugie.stonecutter")

repositories {
    // The Forge repository mirror does not serve every Zstd native classifier.
    if (loaderName == "legacyforge" || loaderName == "neoforge") {
        exclusiveContent {
            forRepository { mavenCentral() }
            filter { includeModule("org.lwjgl", "lwjgl-zstd") }
        }
    }
    flatDir {
        dirs("libs")
    }

    mavenLocal()

    maven {
        url = uri("https://artifex.soh.gg/maven/m3t4f1v3/bp-voxy-packages/")
    }

    if (prop("useRubyOnly").toBoolean()) {
        exclusiveContent {
            forRepository {
                maven {
                    name = "Modrinth"
                    url = uri("https://api.modrinth.com/maven")
                }
            }
            filter {
                includeGroup("maven.modrinth")
            }
        }

        // exclusiveContent {
        //     forRepository {
        //         maven {
        //             name = "CurseForge"
        //             url = uri("https://cursemaven.com")
        //         }
        //     }
        //     filter {
        //         includeGroup("curse.maven")
        //     }
        // }

        maven {
            url = uri("https://maven.shedaniel.me/")
        }

        maven {
            url = uri("https://maven.terraformersmc.com/releases/")
        }

        maven {
            name = "CaffeineMC"
            url = uri("https://maven.caffeinemc.net/releases") // or /snapshots
        }

        exclusiveContent {
            forRepository {
                ivy {
                    name = "github"
                    url = uri("https://github.com/")

                    patternLayout {
                        artifact("/[organisation]/[module]/releases/download/[revision]/[module]-[revision]-[classifier].[ext]")
                    }

                    metadataSources {
                        artifact()
                    }
                }
            }

            filter {
                includeModuleByRegex("[^\\.]+", "nvidium")
            }
        }
        maven {
            name = "Sinytra"
            url = uri("https://maven.su5ed.dev/releases")
        }
    }
}

extensions.configure<StonecutterBuildExtension> {
    constants {
        match(
            stonecutterLoaderName,
            "fabric",   // != "loader" -> false
            "neoforge", // == "loader" -> true
            "forge",    // != "loader" -> false
        )
    }
}

// Source sets are wired per-loader: the shared core (src/main/java) is processed by
// Stonecutter into build/generated/stonecutter/main/java; per-version and per-loader
// sources are added via `sourceJavaDir` / `additionalSourceJavaDirs` (see below) or the
// loader buildscripts. Textual API differences between versions are handled by
// Stonecutter's `replacements.string(...)` DSL configured in settings.gradle.kts.

tasks.withType<Copy>().matching { it.name == "processResources" }.configureEach {
    val commit = try {
        val p = Runtime.getRuntime().exec(arrayOf("git", "rev-parse", "--short", "HEAD"))
        p.inputStream.bufferedReader().readText().trim().ifEmpty { "<UnknownCommit>" }
    } catch (e: Exception) {
        "<UnknownCommit>"
    }
    val buildtime = (System.currentTimeMillis() / 1000L).toString()

    val props = mapOf(
        "version" to modVersion,
        "mod_version" to modVersion,
        "minecraft" to minecraftVersion,
        "commit" to commit,
        "buildtime" to buildtime,
        "mod_name" to modName,
        "mod_id" to modId,
        "mod_license" to "All Rights Reserved",
        "mod_authors" to "MCRcortex",
        "mod_description" to "Noxy is an LoD rendering mod for minecraft",
        "loader_version_range" to "[47,)",
        "forge_version_range" to "[47,)",
        "minecraft_version_range" to "[$minecraftVersion,)",
    )
    inputs.property("modVersion",modVersion)

    filesMatching(listOf("fabric.mod.json", "META-INF/neoforge.mods.toml", "META-INF/mods.toml")) {
        expand(props)
    }
}

version = "$modVersion+$minecraftVersion-$loaderName"

extensions.configure<BasePluginExtension> {
    archivesName.set(prop("archives_base_name"))
}

extensions.configure<SourceSetContainer> {
    named("main") {
        sourceJavaDir?.let { java.srcDir(rootProject.file(it)) }
        additionalSourceJavaDirs.forEach { dir ->
            val f = rootProject.file(dir)
            if (f.exists()) {
                val already = java.srcDirs.any { it.canonicalPath == f.canonicalPath }
                if (!already) java.srcDir(f)
            }
        }
        resources.srcDir("src/main/generated")
    }
}

extensions.configure<JavaPluginExtension> {
    withSourcesJar()
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

tasks.withType<AbstractArchiveTask>().matching { it.name == "jar" || it.name == "remapJar" }.configureEach {
    archiveClassifier.set(nativePlatform)
}

// Trim staging copies only, leaving Gradle's cached dependencies intact for development.
tasks.matching { it.name == "jarJar" || it.name == "processIncludeJars" }.configureEach {
    inputs.property("nativePlatform", nativePlatform)
    doLast {
        val nativeFiles = when (nativePlatform) {
            "windows" -> mapOf(
                "rocksdbjni" to setOf("librocksdbjni-win64.dll"),
                "lz4-java" to setOf("net/jpountz/util/win32/amd64/liblz4-java.so")
            )
            "linux" -> mapOf(
                "rocksdbjni" to setOf("librocksdbjni-linux64.so", "librocksdbjni-linux64-musl.so"),
                "lz4-java" to setOf("net/jpountz/util/linux/amd64/liblz4-java.so")
            )
            else -> mapOf(
                "rocksdbjni" to setOf("librocksdbjni-osx-arm64.jnilib"),
                "lz4-java" to setOf("net/jpountz/util/darwin/aarch64/liblz4-java.dylib")
            )
        }
        for ((name, keep) in nativeFiles) {
            val jar = outputs.files.asFileTree.files.single { it.name.startsWith("$name-") && it.extension == "jar" }.toPath()
            val temporary = jar.resolveSibling(jar.fileName.toString() + ".tmp")
            ZipFile(jar.toFile()).use { source ->
                for (path in keep) {
                    if (source.getEntry(path) == null) throw GradleException("Missing native library: $jar!/$path")
                }
                ZipOutputStream(Files.newOutputStream(temporary)).use { target ->
                    for (entry in source.entries().asSequence()) {
                        if ((!entry.name.endsWith(".dll") && !entry.name.endsWith(".so")
                            && !entry.name.endsWith(".dylib") && !entry.name.endsWith(".jnilib")) || entry.name in keep) {
                            val copy = ZipEntry(entry.name)
                            copy.time = entry.time
                            target.putNextEntry(copy)
                            source.getInputStream(entry).use { it.copyTo(target) }
                            target.closeEntry()
                        }
                    }
                }
            }
            Files.move(temporary, jar, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

tasks.matching { it.name == "createMinecraftArtifacts" }.configureEach {
    dependsOn("stonecutterGenerate")
}

tasks.register<Copy>("buildAndCollect") {
    group = "build"
    from(tasks.named<AbstractArchiveTask>(archiveTaskName).flatMap { it.archiveFile })
    into(rootProject.layout.buildDirectory.file("libs/$modVersion"))
    dependsOn("build")
}

