@file:Suppress("UnstableApiUsage")

import me.cortex.voxy.gradle.prop

extra["loaderName"] = "neoforge"
extra["loaderDisplayName"] = "NeoForge"
extra["archiveTaskName"] = "jar"
extra["sourceJavaDir"] = "src/neoforge/java"
extra["additionalSourceJavaDirs"] = listOf(
    "versions/${prop("deps.minecraft", "minecraft_version")}/src/java"
)

plugins {
    id("net.neoforged.moddev") version "2.0.141"
    id("me.modmuss50.mod-publish-plugin") version "2.0.0-beta.1"
}

apply(from = rootProject.file("build.common.gradle.kts"))

val modId: String by extra
val minecraftVersion: String by extra
val rocksdbVersion: String by extra
val lz4Version: String by extra
val neoForgeVersion = prop("deps.neoforge", "neoforge_version")

val lwjglVersion = "3.3.3"
val nativeClassifier: String by extra

val shadedDependencies = configurations.create("shadedDependencies") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    // Compile against the flat caffeinemc maven jars (api + impl surface); run against the
    // complete Modrinth distribution jar (bundles sodium's core, e.g. Workarounds).
    val sodiumNeoVer = prop("deps.sodium")
    compileOnly("net.caffeinemc:sodium-neoforge-mod:$sodiumNeoVer") { isTransitive = false }
    compileOnly("net.caffeinemc:sodium-neoforge-api:$sodiumNeoVer") { isTransitive = false }
    compileOnly("net.caffeinemc:sodium-neoforge:$sodiumNeoVer") { isTransitive = false }
    runtimeOnly("maven.modrinth:sodium:${prop("deps.sodium.runtime")}")

    val lithiumNeo = prop("deps.lithium")
    compileOnly("maven.modrinth:lithium:$lithiumNeo")

    compileOnly("drouarb:nvidium:${prop("deps.nvidium")}")

    val irisNeo = prop("deps.iris")
    compileOnly("maven.modrinth:iris:$irisNeo")
    runtimeOnly("maven.modrinth:iris:$irisNeo")
    compileOnly(files(providers.gradleProperty("srJar").orElse(rootProject.file("../.upstream/superresolution-api/superresolution-1.21.1-neoforge.jar").absolutePath)))

    val chunkyNeo = prop("deps.chunky")
    compileOnly("maven.modrinth:Chunky:$chunkyNeo")
    runtimeOnly("maven.modrinth:Chunky:$chunkyNeo")

    val viveNeo = prop("deps.vivecraft")
    compileOnly("maven.modrinth:vivecraft:$viveNeo")

    implementation(platform("org.lwjgl:lwjgl-bom:$lwjglVersion"))
    implementation("org.lwjgl:lwjgl")
    implementation("org.lwjgl:lwjgl-zstd:$lwjglVersion")
    runtimeOnly("org.lwjgl:lwjgl:$lwjglVersion:$nativeClassifier")
    runtimeOnly("org.lwjgl:lwjgl-zstd:$lwjglVersion:$nativeClassifier")

    implementation("org.rocksdb:rocksdbjni:$rocksdbVersion")
    implementation("org.lz4:lz4-java:$lz4Version")

    jarJar("org.rocksdb:rocksdbjni:$rocksdbVersion")
    jarJar("org.lz4:lz4-java:$lz4Version")

    shadedDependencies("org.lwjgl:lwjgl-zstd:$lwjglVersion")
    shadedDependencies("org.lwjgl:lwjgl-zstd:$lwjglVersion:$nativeClassifier")
}

tasks.named<Jar>("jar") {
    from(shadedDependencies.elements.map { jars -> jars.map { zipTree(it) } }) {
        exclude("**/module-info.class", "META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// Dev runs (runClient/runServer) don't receive the shaded libraries on their classpath.
// The moddev `additionalRuntimeClasspath` configuration is created when runs are registered,
// so populate it after evaluation with voxy's runtime libraries.
afterEvaluate {
    listOf(
        "org.rocksdb:rocksdbjni:$rocksdbVersion",
        "org.lz4:lz4-java:$lz4Version",
        "org.lwjgl:lwjgl-zstd:$lwjglVersion",
        "org.lwjgl:lwjgl-zstd:$lwjglVersion:$nativeClassifier",
    ).forEach { dependencies.add("additionalRuntimeClasspath", it) }
}

afterEvaluate {
    sourceSets.named("main") {
        java.setSrcDirs(listOf(
            layout.buildDirectory.dir("generated/stonecutter/main/java"),
            rootProject.file("src/neoforge/java"),
            rootProject.file("versions/$minecraftVersion/src/java"),
        ))
        resources.setSrcDirs(listOf(
            layout.buildDirectory.dir("generated/stonecutter/main/resources"),
            file("src/main/resources"),
        ))
    }
}

tasks.matching { it.name in listOf("compileJava", "processResources", "sourcesJar") }.configureEach {
    dependsOn("stonecutterGenerate")
}

tasks.named<ProcessResources>("processResources") {
    exclude("voxy.accesswidener")
}

neoForge {
    version = neoForgeVersion
    accessTransformers.from("src/main/resources/META-INF/accesstransformer.cfg")
    validateAccessTransformers = true

    if (providers.gradleProperty("deps.parchment").isPresent) {
        parchment {
            val parchmentValue = providers.gradleProperty("deps.parchment").get()
            val (mc, ver) = parchmentValue.split(':')
            mappingsVersion = ver
            minecraftVersion = mc
        }
    }

    runs {
        register("client") {
            gameDirectory = file("run/")
            client()
        }
        register("server") {
            gameDirectory = file("run/")
            server()
        }
    }

    mods {
        register(modId) {
            sourceSet(sourceSets["main"])
        }
    }
}
