import org.apache.tools.ant.filters.ReplaceTokens
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.1.20"
    kotlin("plugin.serialization") version "2.1.20"
    `java-library`
    `maven-publish`
}

group = "io.github.mochilabs.mixer"

// Version follows the release tag. GitHub Releases pass it via `-Pversion=`
// (release.yml); local/dev builds without a tag fall back to a snapshot so
// the jar is never mislabeled with a stale version. A leading `v` is stripped
// so `v1.2.3` produces `lavalink_mixer-1.2.3.jar`.
val taggedVersion: String? = (
    providers.environmentVariable("MIXER_VERSION").orNull
        ?: (project.findProperty("version") as? String)?.takeIf { it != "unspecified" }
    )?.removePrefix("v")?.takeIf { it.isNotEmpty() }
version = taggedVersion
    ?: runCatching {
        val git = providers.exec { commandLine("git", "describe", "--tags", "--exact-match") }.standardOutput.asText.get().trim()
        git.removePrefix("v").takeIf { it.isNotEmpty() }
    }.getOrNull()
    ?: "0.0.0-SNAPSHOT"

val buildNative: Boolean =
    providers.gradleProperty("buildNative").orNull.equals("true", ignoreCase = true) ||
        providers.environmentVariable("MIXER_BUILD_NATIVE").orNull.equals("true", ignoreCase = true)
val nativeTarget: String? =
    providers.gradleProperty("nativeTarget").orNull?.trim()?.takeIf { it.isNotEmpty() }
val nativeTestHooks: Boolean =
    providers.gradleProperty("nativeTestHooks").orNull.equals("true", ignoreCase = true)
val nativeResourcesDir: File =
    providers.gradleProperty("nativeResourcesDir").orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { file(it) }
        ?: layout.buildDirectory.dir("generated/resources").get().asFile

fun nativeResourceSubdirAndLib(targetTriple: String?): Pair<String, String> {
    if (targetTriple != null) {
        return when (targetTriple) {
            "x86_64-unknown-linux-gnu" -> "linux-x86-64" to "libmixer_native.so"
            "aarch64-unknown-linux-gnu" -> "linux-aarch64" to "libmixer_native.so"
            "x86_64-unknown-linux-musl" -> "linux-musl-x86-64" to "libmixer_native.so"
            "aarch64-unknown-linux-musl" -> "linux-musl-aarch64" to "libmixer_native.so"
            "aarch64-apple-darwin", "x86_64-apple-darwin" -> "darwin" to "libmixer_native.dylib"
            "x86_64-pc-windows-msvc", "x86_64-pc-windows-gnu" -> "win-x86-64" to "mixer_native.dll"
            else -> throw GradleException("Unsupported -PnativeTarget=$targetTriple")
        }
    }
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    val isArm64 = arch == "aarch64" || arch == "arm64"
    val isX64 = arch == "amd64" || arch == "x86_64"
    return when {
        os.contains("linux") && isX64 -> "linux-x86-64" to "libmixer_native.so"
        os.contains("linux") && isArm64 -> "linux-aarch64" to "libmixer_native.so"
        os.contains("mac") || os.contains("darwin") -> "darwin" to "libmixer_native.dylib"
        os.contains("win") && isX64 -> "win-x86-64" to "mixer_native.dll"
        else -> throw GradleException("Unsupported host platform for native build: os=$os arch=$arch")
    }
}

repositories {
    mavenCentral()
    maven("https://maven.lavalink.dev/releases")
}

dependencies {
    // Provided by the Lavalink server at runtime (transitively includes
    // spring-context/spring-web for @Service/@RestController and
    // kotlinx-serialization-json for filter config parsing).
    compileOnly("dev.arbjerg.lavalink:plugin-api:4.2.2")
    // Must match the Lavaplayer version the server runs.
    compileOnly("dev.arbjerg:lavaplayer:2.2.6")
    compileOnly("dev.arbjerg:lavadsp:0.7.8")
    // lavadsp declares this runtime-only, but TimescaleConverter extends its
    // NativeResourceHolder; Lavalink ships it alongside lavadsp.
    compileOnly("dev.arbjerg:native-loader:0.0.1")
    // compileOnly is not inherited by tests in Gradle; tests also execute code
    // touching these APIs, so they need runtime presence too.
    testImplementation("dev.arbjerg.lavalink:plugin-api:4.2.2")
    testImplementation("dev.arbjerg:lavaplayer:2.2.6")
    testImplementation("dev.arbjerg:lavadsp:0.7.8")
    testImplementation("dev.arbjerg:native-loader:0.0.1")

    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5:2.1.20")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.10.3")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

sourceSets["main"].resources.srcDir(nativeResourcesDir)

tasks {
    val buildNativeLib = register<Exec>("buildNative") {
        group = "build"
        description = "Opt-in Cargo release build of mixer-native (enable with -PbuildNative=true)."
        workingDir = projectDir
        val cmd = mutableListOf("cargo", "build", "--release", "--manifest-path", "mixer-native/Cargo.toml")
        if (nativeTarget != null) {
            cmd.addAll(listOf("--target", nativeTarget))
        }
        if (nativeTestHooks) {
            cmd.addAll(listOf("--features", "test-hooks"))
        }
        commandLine(cmd)
        inputs.dir("mixer-native/src")
        inputs.file("mixer-native/Cargo.toml")
        outputs.upToDateWhen { false }
    }

    val copyNativeResources = register<Copy>("copyNativeResources") {
        group = "build"
        description = "Copies the compiled mixer_native library into native-loader resource layout."
        dependsOn(buildNativeLib)
        val (subdir, libName) = nativeResourceSubdirAndLib(nativeTarget)
        val cargoOutDir = if (nativeTarget != null) {
            file("mixer-native/target/$nativeTarget/release")
        } else {
            file("mixer-native/target/release")
        }
        from(cargoOutDir) {
            include(libName)
            exclude("**/*.pdb", "**/*.d", "**/*.lib")
        }
        into(File(nativeResourcesDir, "natives/$subdir"))
    }

    register<Exec>("cargoTest") {
        group = "verification"
        description = "Runs Rust unit tests for mixer-native."
        workingDir = projectDir
        commandLine("cargo", "test", "--manifest-path", "mixer-native/Cargo.toml")
    }

    register<JavaExec>("adaptiveCalibration") {
        group = "verification"
        description = "Evaluate adaptive transitions for an explicit local WAV pair manifest."
        dependsOn("testClasses")
        classpath = sourceSets["test"].runtimeClasspath
        mainClass.set("io.github.mochilabs.mixer.AdaptiveCalibration")
        doFirst {
            args(
                providers.gradleProperty("pairsFile").orNull ?: throw GradleException("Provide -PpairsFile=/absolute/path/to/pairs.tsv"),
                providers.gradleProperty("scanMs").getOrElse("30000"),
                providers.gradleProperty("outputFile").getOrElse("build/adaptive-measurements.tsv"),
            )
        }
    }
    register<JavaExec>("bpmCalibration") {
        group = "verification"
        description = "Measure head/tail BPM grids for local WAV files (opt-in)."
        dependsOn("testClasses")
        classpath = sourceSets["test"].runtimeClasspath
        mainClass.set("io.github.mochilabs.mixer.BpmCalibration")
        doFirst {
            val audioDir = providers.gradleProperty("audioDir").orNull
                ?: throw GradleException("Provide -PaudioDir=/absolute/path/to/wavs")
            args(
                audioDir,
                providers.gradleProperty("scanMs").getOrElse("30000"),
                providers.gradleProperty("outputFile").getOrElse("build/bpm-measurements.tsv"),
            )
        }
    }

    register<JavaExec>("spatialBenchmark") {
        group = "verification"
        description = "Benchmark Kotlin vs Native Spatial DSP across 1/10/50/100 simulated guilds."
        dependsOn("testClasses")
        classpath = sourceSets["test"].runtimeClasspath
        mainClass.set("io.github.mochilabs.mixer.SpatialBenchmark")
    }

    register<JavaExec>("analysisBenchmark") {
        group = "verification"
        description = "Benchmark Kotlin vs Native Phase 2 Offline Analysis."
        dependsOn("testClasses")
        classpath = sourceSets["test"].runtimeClasspath
        mainClass.set("io.github.mochilabs.mixer.AnalysisBenchmark")
    }

    register<JavaExec>("timescaleBenchmark") {
        group = "verification"
        description = "Benchmark LinkedTimescaleFilter (SoundTouch) vs NativeTimescaleFilter (Rust SIMD WSOLA)."
        dependsOn("testClasses")
        classpath = sourceSets["test"].runtimeClasspath
        mainClass.set("io.github.mochilabs.mixer.TimescaleBenchmark")
    }

    named<Jar>("jar") {
        metaInf { from("LICENSE", "NOTICE") }
    }

    named<Test>("test") {
        useJUnitPlatform()
        listOf(
            "mixer.native.enabled",
            "mixer.native.spatial.enabled",
            "mixer.native.analysis.enabled",
            "mixer.native.timescale.enabled",
        ).forEach { key ->
            System.getProperty(key)?.let { systemProperty(key, it) }
        }
        systemProperty("mixer.native.testHooks", nativeTestHooks.toString())
        systemProperty("mixer.native.built", buildNative.toString())
    }

    processResources {
        if (buildNative) {
            dependsOn(copyNativeResources)
        }
        // The version token must invalidate this task when the version changes;
        // otherwise an incremental build reuses stale @version@ output (the
        // descriptor keeps the previous version while the JAR name changes).
        inputs.property("version", project.version.toString())
        // Only the descriptor: filtering reads files as text and would corrupt the bundled HRTF WAVs
        // and any bundled native binaries under natives/**.
        filesMatching("**/*.properties") {
            filter(ReplaceTokens::class, mapOf("tokens" to mapOf("version" to project.version.toString())))
        }
    }

    // GitHub Packages publish. CI (publish.yml) authenticates with
    // GRADLE_PUBLISH_USER/GRADLE_PUBLISH_KEY; local publishes read the same
    // properties or fall back to a read-only anonymous query.
    publishing {
        publications {
            register<MavenPublication>("plugin") {
                from(project.components.getByName("java"))
                artifactId = "mixer-plugin"
                pom {
                    name.set("mixer-plugin")
                    description.set("Lavalink v4 plugin: gapless, crossfade, TTS ducking, and volume normalization")
                    url.set("https://github.com/mochilabs/lavalink_mixer")
                    licenses {
                        license {
                            name.set("Apache-2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        }
                    }
                }
            }
        }
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/mochilabs/lavalink_mixer")
                credentials {
                    username = (findProperty("gpr.user") as String?) ?: System.getenv("GRADLE_PUBLISH_USER") ?: ""
                    password = (findProperty("gpr.key") as String?) ?: System.getenv("GRADLE_PUBLISH_KEY") ?: ""
                }
            }
        }
    }
}
