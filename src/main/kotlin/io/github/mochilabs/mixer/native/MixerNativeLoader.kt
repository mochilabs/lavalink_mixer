package io.github.mochilabs.mixer

import com.github.natanbc.nativeloader.LibraryBinaryLoader
import com.github.natanbc.nativeloader.SystemNativeLibraryProperties
import com.github.natanbc.nativeloader.system.SystemType
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loads the bundled `mixer_native` binary once and gates access with ABI checks, system
 * properties, and reports the outcome through [NativeLog].
 *
 * Uses `dev.arbjerg:native-loader` only for platform detection and resource lookup, then calls
 * [System.load] directly from this class. `NativeLibLoader.load()` cannot be called directly
 * because `native-loader` lives in Lavalink's parent classloader whereas `NativeBridge` lives in
 * the plugin's `PluginClassLoader`; the JVM binds `System.load` to the caller's classloader, so
 * loading through `NativeLibLoader` causes `UnsatisfiedLinkError` on every plugin JNI call.
 */
internal object MixerNativeLoader {
    const val LIB_NAME = "mixer_native"
    const val PROP_ENABLED = "mixer.native.enabled"
    const val PROP_SPATIAL_ENABLED = "mixer.native.spatial.enabled"
    const val PROP_ANALYSIS_ENABLED = "mixer.native.analysis.enabled"
    const val PROP_TIMESCALE_ENABLED = "mixer.native.timescale.enabled"

    private val loadLock = Any()
    private val globalDisabled = AtomicBoolean(false)

    @Volatile private var state: LoadState = LoadState.Unloaded
    @Volatile private var runtimeDisableReason: String? = null

    data class InfoSnapshot(
        val nativeLoaded: Boolean,
        val nativeAbiVersion: Int?,
        val nativeFeatures: Int,
        val nativeFallbackReason: String?,
    )

    private sealed class LoadState {
        data object Unloaded : LoadState()
        data class Loaded(val abiVersion: Int, val features: Int) : LoadState()
        data class Failed(val reason: String) : LoadState()
    }

    /** Loads the library on first call and caches the outcome for the process lifetime. */
    fun ensureLoaded(
        configEnabled: Boolean = true,
        loaderAction: () -> Unit = ::defaultLoad,
        abiProbe: () -> Int = NativeBridge::nativeAbiVersion,
        featuresProbe: () -> Int = NativeBridge::nativeBuildFeatures,
    ): Boolean {
        if (!isEnabledBySystemProperty(PROP_ENABLED)) {
            return false
        }
        if (!configEnabled || globalDisabled.get()) {
            return false
        }
        when (val current = state) {
            is LoadState.Loaded -> return true
            is LoadState.Failed -> return false
            LoadState.Unloaded -> Unit
        }
        synchronized(loadLock) {
            when (val current = state) {
                is LoadState.Loaded -> return true
                is LoadState.Failed -> return false
                LoadState.Unloaded -> Unit
            }
            val result = tryLoad(loaderAction, abiProbe, featuresProbe)
            state = result
            return result is LoadState.Loaded
        }
    }

    fun isLoaded(): Boolean = !globalDisabled.get() && isEnabledBySystemProperty(PROP_ENABLED) && state is LoadState.Loaded

    fun abiVersion(): Int? = (state as? LoadState.Loaded)?.abiVersion

    fun buildFeatures(): Int = (state as? LoadState.Loaded)?.features ?: 0

    fun isFeatureAvailable(featureBit: Int, configEnabled: Boolean, featureConfigEnabled: Boolean, featureProp: String): Boolean {
        if (!configEnabled || !featureConfigEnabled) return false
        if (!isEnabledBySystemProperty(PROP_ENABLED) || !isEnabledBySystemProperty(featureProp)) return false
        if (!ensureLoaded(configEnabled)) return false
        return (buildFeatures() and featureBit) != 0
    }

    fun isSpatialAvailable(configEnabled: Boolean, spatialEnabled: Boolean): Boolean =
        isFeatureAvailable(NativeBridge.FEATURE_SPATIAL, configEnabled, spatialEnabled, PROP_SPATIAL_ENABLED)

    fun isAnalysisAvailable(configEnabled: Boolean, analysisEnabled: Boolean): Boolean =
        isFeatureAvailable(NativeBridge.FEATURE_ANALYSIS, configEnabled, analysisEnabled, PROP_ANALYSIS_ENABLED)

    fun isTimescaleAvailable(configEnabled: Boolean, timescaleEnabled: Boolean): Boolean =
        isFeatureAvailable(NativeBridge.FEATURE_TIMESCALE, configEnabled, timescaleEnabled, PROP_TIMESCALE_ENABLED)

    fun infoSnapshot(configEnabled: Boolean = true): InfoSnapshot {
        val loaded = state as? LoadState.Loaded
        val reason = when {
            !configEnabled -> "disabled_by_config"
            !isEnabledBySystemProperty(PROP_ENABLED) -> "disabled_by_system_property"
            globalDisabled.get() -> runtimeDisableReason ?: "disabled_after_runtime_error"
            loaded != null -> null
            state is LoadState.Failed -> (state as LoadState.Failed).reason
            else -> "not_loaded"
        }
        return InfoSnapshot(
            nativeLoaded = loaded != null && configEnabled && !globalDisabled.get() && isEnabledBySystemProperty(PROP_ENABLED),
            nativeAbiVersion = loaded?.abiVersion,
            nativeFeatures = loaded?.features ?: 0,
            nativeFallbackReason = reason,
        )
    }

    /**
     * One startup line with the implementation each DSP module will use and why. A failed load
     * was already reported by [ensureLoaded].
     */
    fun logStatus(config: MixerConfig) {
        when {
            !config.nativeEnabled -> NativeLog.info("off (mixer.nativeEnabled=false); all DSP uses Kotlin/lavadsp")
            !isEnabledBySystemProperty(PROP_ENABLED) -> NativeLog.info("off (-D$PROP_ENABLED); all DSP uses Kotlin/lavadsp")
            state is LoadState.Loaded -> NativeLog.info(
                listOf(
                    "spatial=" + implementation(NativeBridge.FEATURE_SPATIAL, config.nativeSpatialEnabled, "nativeSpatialEnabled", PROP_SPATIAL_ENABLED),
                    "analysis=" + implementation(NativeBridge.FEATURE_ANALYSIS, config.nativeAnalysisEnabled, "nativeAnalysisEnabled", PROP_ANALYSIS_ENABLED),
                    "timescale=" + implementation(NativeBridge.FEATURE_TIMESCALE, config.nativeTimescaleEnabled, "nativeTimescaleEnabled", PROP_TIMESCALE_ENABLED),
                ).joinToString(", "),
            )
        }
    }

    private fun implementation(featureBit: Int, configEnabled: Boolean, configKey: String, property: String): String = when {
        !configEnabled -> "kotlin (mixer.$configKey=false)"
        !isEnabledBySystemProperty(property) -> "kotlin (-D$property)"
        buildFeatures() and featureBit == 0 -> "kotlin (not in this build)"
        else -> "native"
    }

    /** Trips a process-wide fallback switch after a native panic. Logged once, never throttled. */
    fun disableGlobally(reason: String) {
        runtimeDisableReason = reason
        if (globalDisabled.compareAndSet(false, true)) {
            NativeLog.error("disabled for all guilds after a panic ($reason); new DSP uses Kotlin/lavadsp until Lavalink restarts")
        }
    }

    private fun tryLoad(
        loaderAction: () -> Unit,
        abiProbe: () -> Int,
        featuresProbe: () -> Int,
    ): LoadState {
        val platform = "${System.getProperty("os.name")}/${System.getProperty("os.arch")}"
        val startedAt = System.nanoTime()
        return try {
            loaderAction()
            val abi = abiProbe()
            if (abi != NativeBridge.ABI_VERSION) {
                NativeLog.warnOnce(
                    "library ABI $abi does not match the plugin's ${NativeBridge.ABI_VERSION} on $platform; " +
                        "all DSP uses Kotlin/lavadsp. Rebuild the JAR and the library together.",
                )
                return LoadState.Failed("abi_mismatch:expected=${NativeBridge.ABI_VERSION},actual=$abi")
            }
            val features = featuresProbe()
            val simd = runCatching { NativeBridge.nativeSimdLevel() }.map(::simdName).getOrDefault("unknown")
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            NativeLog.info("loaded in $elapsedMs ms: platform=$platform abi=$abi features=0x${Integer.toHexString(features)} simd=$simd")
            LoadState.Loaded(abi, features)
        } catch (t: Throwable) {
            when (t) {
                is UnsatisfiedLinkError,
                is NoClassDefFoundError,
                is SecurityException,
                is IllegalArgumentException,
                is IllegalStateException,
                is IOException -> {
                    val reason = "${t.javaClass.simpleName}: ${t.message ?: "load failed"}"
                    // Expected for a JAR built without Rust, so the stack trace stays at DEBUG.
                    NativeLog.warnOnce("not available on $platform ($reason); all DSP uses Kotlin/lavadsp")
                    NativeLog.debug(t) { "load failure details" }
                    LoadState.Failed(reason)
                }
                else -> throw t
            }
        }
    }

    private fun simdName(level: Int): String = when (level) {
        0 -> "scalar (slow: this CPU lacks AVX2/FMA)"
        1 -> "avx2+fma"
        2 -> "neon"
        else -> "unknown"
    }

    private fun defaultLoad() {
        val properties = SystemNativeLibraryProperties(LIB_NAME, "nativeloader.")
        val explicitPath = properties.libraryPath()
        if (explicitPath != null) {
            System.load(Paths.get(explicitPath).toAbsolutePath().toString())
            return
        }

        val systemType = SystemType.detect(properties)
        val libraryFileName = systemType.formatLibraryName(LIB_NAME)
        val explicitDir = properties.libraryDirectory()
        if (explicitDir != null) {
            System.load(Paths.get(explicitDir, libraryFileName).toAbsolutePath().toString())
            return
        }

        val resourceStream = LibraryBinaryLoader.fromResources(MixerNativeLoader::class.java)
            .loadLibrary(systemType, LIB_NAME)
            ?: throw UnsatisfiedLinkError(
                "Bundled native library not found at /natives/${systemType.formatSystemName()}/$libraryFileName",
            )

        val extractedFile = resourceStream.use { input ->
            val extractionDir = createExtractionDirectory(properties.extractionPath())
            val target = extractionDir.resolve(libraryFileName)
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
            setPosixExecutableIfSupported(target)
            target.toFile().deleteOnExit()
            target
        }

        // Must be invoked directly from a class in the plugin ClassLoader so HotSpot registers
        // the library against the same ClassLoader that defines NativeBridge and domain bridges.
        System.load(extractedFile.toAbsolutePath().toString())
    }

    private fun createExtractionDirectory(configuredPath: String?): Path {
        val dir = if (configuredPath != null) {
            val base = Paths.get(configuredPath)
            Files.createDirectories(base)
            Files.createTempDirectory(base, "mixer-native-")
        } else {
            Files.createTempDirectory("mixer-native-")
        }
        dir.toFile().deleteOnExit()
        return dir
    }

    private fun setPosixExecutableIfSupported(path: Path) {
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }
    }

    internal fun isEnabledBySystemProperty(key: String): Boolean {
        val raw = System.getProperty(key)?.trim()?.lowercase() ?: return true
        return raw != "false" && raw != "0" && raw != "off"
    }

    /** Test seam to reset cached load state between unit tests. */
    internal fun resetForTest() {
        synchronized(loadLock) {
            state = LoadState.Unloaded
            globalDisabled.set(false)
            runtimeDisableReason = null
            NativeLog.resetForTest()
        }
    }
}
