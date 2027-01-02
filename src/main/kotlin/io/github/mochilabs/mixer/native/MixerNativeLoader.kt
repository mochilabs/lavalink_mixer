package io.github.mochilabs.mixer

import com.github.natanbc.nativeloader.NativeLibLoader
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Loads the bundled `mixer_native` binary once through `dev.arbjerg:native-loader:0.0.1`
 * and gates access with ABI checks, system properties, and throttled fallback logging.
 */
internal object MixerNativeLoader {
    const val LIB_NAME = "mixer_native"
    const val PROP_ENABLED = "mixer.native.enabled"
    const val PROP_SPATIAL_ENABLED = "mixer.native.spatial.enabled"
    const val PROP_ANALYSIS_ENABLED = "mixer.native.analysis.enabled"
    const val PROP_TIMESCALE_ENABLED = "mixer.native.timescale.enabled"

    private const val WARN_THROTTLE_MS = 60_000L

    private val log = LoggerFactory.getLogger(MixerNativeLoader::class.java)
    private val loadLock = Any()
    private val globalDisabled = AtomicBoolean(false)
    private val lastWarnAt = AtomicLong(0L)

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

    /** Trips a process-wide fallback switch after a fatal native error (e.g., repeated panics). */
    fun disableGlobally(reason: String, cause: Throwable? = null) {
        runtimeDisableReason = reason
        if (globalDisabled.compareAndSet(false, true)) {
            warnThrottled("Disabling mixer_native globally, falling back to Kotlin: {}", reason, cause)
        }
    }

    fun warnThrottled(message: String, detail: String, cause: Throwable? = null) {
        val now = System.currentTimeMillis()
        val prev = lastWarnAt.get()
        if (now - prev >= WARN_THROTTLE_MS && lastWarnAt.compareAndSet(prev, now)) {
            if (cause != null) {
                log.warn(message, detail, cause)
            } else {
                log.warn(message, detail)
            }
        }
    }

    private fun tryLoad(
        loaderAction: () -> Unit,
        abiProbe: () -> Int,
        featuresProbe: () -> Int,
    ): LoadState {
        return try {
            loaderAction()
            val abi = abiProbe()
            if (abi != NativeBridge.ABI_VERSION) {
                val reason = "abi_mismatch:expected=${NativeBridge.ABI_VERSION},actual=$abi"
                warnThrottled("mixer_native ABI mismatch; falling back to Kotlin ({})", reason)
                return LoadState.Failed(reason)
            }
            val features = featuresProbe()
            log.info("mixer_native loaded: abiVersion={} features=0x{}", abi, Integer.toHexString(features))
            LoadState.Loaded(abi, features)
        } catch (t: Throwable) {
            when (t) {
                is UnsatisfiedLinkError,
                is NoClassDefFoundError,
                is SecurityException,
                is IllegalStateException,
                is java.io.IOException -> {
                    val reason = "${t.javaClass.simpleName}: ${t.message ?: "load failed"}"
                    warnThrottled("mixer_native unavailable; falling back to Kotlin ({})", reason, t)
                    LoadState.Failed(reason)
                }
                else -> throw t
            }
        }
    }

    private fun defaultLoad() {
        NativeLibLoader.create(MixerNativeLoader::class.java, LIB_NAME).load()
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
            lastWarnAt.set(0L)
        }
    }
}
