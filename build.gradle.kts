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

tasks {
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

    named<Jar>("jar") {
        metaInf { from("LICENSE", "NOTICE") }
    }

    named<Test>("test") {
        useJUnitPlatform()
    }

    processResources {
        // The version token must invalidate this task when the version changes;
        // otherwise an incremental build reuses stale @version@ output (the
        // descriptor keeps the previous version while the JAR name changes).
        inputs.property("version", project.version.toString())
        // Only the descriptor: filtering reads files as text and would corrupt the bundled HRTF WAVs.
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
