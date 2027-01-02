package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.URLClassLoader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MixerNativeLoaderTest {
    private val originalProps = listOf(
        MixerNativeLoader.PROP_ENABLED,
        MixerNativeLoader.PROP_SPATIAL_ENABLED,
        MixerNativeLoader.PROP_ANALYSIS_ENABLED,
        MixerNativeLoader.PROP_TIMESCALE_ENABLED,
    ).associateWith { System.getProperty(it) }

    @AfterEach
    fun tearDown() {
        MixerNativeLoader.resetForTest()
        for ((key, value) in originalProps) {
            if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        }
    }

    @Test
    fun `missing native library falls back cleanly`() {
        System.clearProperty(MixerNativeLoader.PROP_ENABLED)
        MixerNativeLoader.resetForTest()
        val loaded = MixerNativeLoader.ensureLoaded(
            configEnabled = true,
            loaderAction = { throw UnsatisfiedLinkError("simulated missing binary") },
        )
        assertFalse(loaded)
        val info = MixerNativeLoader.infoSnapshot()
        assertFalse(info.nativeLoaded)
        assertNull(info.nativeAbiVersion)
        assertEquals(0, info.nativeFeatures)
        assertNotNull(info.nativeFallbackReason)
        assertTrue(info.nativeFallbackReason!!.contains("UnsatisfiedLinkError"))
    }

    @Test
    fun `abi mismatch is rejected and cached as failed`() {
        System.clearProperty(MixerNativeLoader.PROP_ENABLED)
        MixerNativeLoader.resetForTest()
        var attempts = 0
        val loaded = MixerNativeLoader.ensureLoaded(
            configEnabled = true,
            loaderAction = { attempts++ },
            abiProbe = { NativeBridge.ABI_VERSION + 99 },
            featuresProbe = { NativeBridge.FEATURE_SPATIAL },
        )
        assertFalse(loaded)
        assertEquals(1, attempts)
        val retry = MixerNativeLoader.ensureLoaded(
            configEnabled = true,
            loaderAction = { attempts++ },
            abiProbe = { NativeBridge.ABI_VERSION },
            featuresProbe = { NativeBridge.FEATURE_SPATIAL },
        )
        assertFalse(retry)
        assertEquals(1, attempts)
        assertTrue(MixerNativeLoader.infoSnapshot().nativeFallbackReason!!.contains("abi_mismatch"))
    }

    @Test
    fun `feature bits and system properties gate individual phases`() {
        System.clearProperty(MixerNativeLoader.PROP_ENABLED)
        System.clearProperty(MixerNativeLoader.PROP_SPATIAL_ENABLED)
        System.setProperty(MixerNativeLoader.PROP_ANALYSIS_ENABLED, "false")
        MixerNativeLoader.resetForTest()

        assertTrue(
            MixerNativeLoader.ensureLoaded(
                configEnabled = true,
                loaderAction = {},
                abiProbe = { NativeBridge.ABI_VERSION },
                featuresProbe = { NativeBridge.FEATURE_SPATIAL or NativeBridge.FEATURE_ANALYSIS },
            )
        )
        assertTrue(MixerNativeLoader.isSpatialAvailable(configEnabled = true, spatialEnabled = true))
        assertFalse(MixerNativeLoader.isSpatialAvailable(configEnabled = true, spatialEnabled = false))
        assertFalse(MixerNativeLoader.isAnalysisAvailable(configEnabled = true, analysisEnabled = true))
        assertFalse(MixerNativeLoader.isTimescaleAvailable(configEnabled = true, timescaleEnabled = true))
        assertEquals(NativeBridge.ABI_VERSION, MixerNativeLoader.infoSnapshot().nativeAbiVersion)
        assertNull(MixerNativeLoader.infoSnapshot().nativeFallbackReason)
    }

    @Test
    fun `master system property disables native loading and info endpoint reports fallback`() {
        System.setProperty(MixerNativeLoader.PROP_ENABLED, "false")
        MixerNativeLoader.resetForTest()
        var called = false
        assertFalse(MixerNativeLoader.ensureLoaded(configEnabled = true, loaderAction = { called = true }))
        assertFalse(called)

        val plugin = MixerPlugin(DefaultAudioPlayerManager(), MixerConfig())
        try {
            val body = MixerRestHandler(plugin).info().body!!
            assertFalse(body.nativeLoaded)
            assertEquals("disabled_by_system_property", body.nativeFallbackReason)
        } finally {
            plugin.destroy()
        }
    }

    @Test
    fun `config disabled reports disabled_by_config on mixer info`() {
        System.clearProperty(MixerNativeLoader.PROP_ENABLED)
        MixerNativeLoader.resetForTest()
        val config = MixerConfig().apply { nativeEnabled = false }
        val plugin = MixerPlugin(DefaultAudioPlayerManager(), config)
        try {
            val body = MixerRestHandler(plugin).info().body!!
            assertFalse(body.nativeLoaded)
            assertEquals("disabled_by_config", body.nativeFallbackReason)
        } finally {
            plugin.destroy()
        }
    }

    @Test
    fun `bundled native library loads and test hooks guard lifecycle bounds and panics`() {
        val built = System.getProperty("mixer.native.built")?.toBoolean() == true
        val testHooks = System.getProperty("mixer.native.testHooks")?.toBoolean() == true
        val enabled = MixerNativeLoader.isEnabledBySystemProperty(MixerNativeLoader.PROP_ENABLED)
        assumeTrue(built && testHooks && enabled, "Run with -PbuildNative=true -PnativeTestHooks=true")

        MixerNativeLoader.resetForTest()
        assertTrue(MixerNativeLoader.ensureLoaded(configEnabled = true))
        val info = MixerNativeLoader.infoSnapshot()
        assertTrue(info.nativeLoaded)
        assertEquals(NativeBridge.ABI_VERSION, info.nativeAbiVersion)
        val expectedFeatures = NativeBridge.FEATURE_SPATIAL or NativeBridge.FEATURE_ANALYSIS or NativeBridge.FEATURE_TIMESCALE
        assertEquals(expectedFeatures, info.nativeFeatures)
        assertNull(info.nativeFallbackReason)

        // Panic must be caught by catch_unwind and returned as NativeError.PANIC.
        assertEquals(NativeError.PANIC.code, NativeBridge.nativeTestPanic())
        assertEquals(NativeError.PANIC.code, NativeBridge.nativeLastError())
        assertEquals("PANIC: intentional test panic", NativeError.describe(NativeError.PANIC.code))
        assertNull(NativeBridge.nativeTakeLastPanic())

        // Invalid constructor arg returns 0 handle + LAST_ERROR = INVALID_ARG.
        assertEquals(0L, NativeBridge.nativeTestCreate(Float.NaN))
        assertEquals(NativeError.INVALID_ARG.code, NativeBridge.nativeLastError())

        // Happy-path DirectByteBuffer zero-copy roundtrip + bounds checks.
        val ptr = NativeBridge.nativeTestCreate(2.0f)
        assertTrue(ptr != 0L)
        val handle = NativeHandle(ptr) { NativeBridge.nativeTestDestroy(it) }
        val buf = DirectFloatBuffer(8)
        buf.reset()
        for (i in 0 until 8) buf.floats.put(i.toFloat())
        val ok = handle.withHandle(NativeError.INVALID_HANDLE.code) {
            NativeBridge.nativeTestProcess(it, buf.bytes, 0, 8)
        }
        assertEquals(NativeError.OK.code, ok)
        for (i in 0 until 8) {
            assertEquals(i * 2.0f, buf.floats.get(i))
        }

        // Bounds & overflow checks return error codes instead of crashing.
        assertEquals(
            NativeError.BUFFER_TOO_SMALL.code,
            handle.withHandle(-999) { NativeBridge.nativeTestProcess(it, buf.bytes, 4, 5) },
        )
        assertEquals(
            NativeError.INVALID_ARG.code,
            handle.withHandle(-999) { NativeBridge.nativeTestProcess(it, buf.bytes, -1, 2) },
        )
        assertEquals(
            NativeError.BUFFER_TOO_SMALL.code,
            handle.withHandle(-999) { NativeBridge.nativeTestProcess(it, buf.bytes, Int.MAX_VALUE, 2) },
        )

        // Misaligned sliced DirectByteBuffer returns MISALIGNED (if platform exposes unaligned slice).
        val raw = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder())
        raw.position(1)
        val misaligned = raw.slice().order(ByteOrder.nativeOrder())
        assertEquals(
            NativeError.MISALIGNED.code,
            handle.withHandle(-999) { NativeBridge.nativeTestProcess(it, misaligned, 0, 4) },
        )

        // Lifecycle & double-free safety.
        handle.close()
        handle.close()
        assertEquals(
            NativeError.INVALID_HANDLE.code,
            NativeBridge.nativeTestProcess(0L, buf.bytes, 0, 4),
        )
    }

    @Test
    fun `native library loads and resolves JNI symbols in an isolated plugin child classloader`() {
        val built = System.getProperty("mixer.native.built")?.toBoolean() == true
        val enabled = MixerNativeLoader.isEnabledBySystemProperty(MixerNativeLoader.PROP_ENABLED)
        assumeTrue(built && enabled, "Run with -PbuildNative=true")

        val pluginClassesUrl = MixerNativeLoader::class.java.protectionDomain.codeSource.location
        val resourcesUrl = MixerNativeLoader::class.java.getResource("/natives/")?.toURI()
            ?.let { uri ->
                // Strip the trailing "/natives/" to get the resources root URL.
                java.net.URI(uri.toString().removeSuffix("natives/")).toURL()
            }
        val urls = listOfNotNull(pluginClassesUrl, resourcesUrl).distinct().toTypedArray()

        // Mirrors Lavalink's PluginClassLoader: plugin classes (io.github.mochilabs.mixer.*) are
        // loaded child-first, while shared server libraries (including dev.arbjerg:native-loader)
        // stay in the parent classloader.
        val childLoader = object : URLClassLoader(urls, MixerNativeLoader::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("io.github.mochilabs.mixer.")) {
                    synchronized(getClassLoadingLock(name)) {
                        val existing = findLoadedClass(name)
                        val loaded = existing ?: findClass(name)
                        if (resolve) resolveClass(loaded)
                        return loaded
                    }
                }
                return super.loadClass(name, resolve)
            }
        }

        childLoader.use { loader ->
            val childMixerLoaderClass = loader.loadClass("io.github.mochilabs.mixer.MixerNativeLoader")
            val childNativeBridgeClass = loader.loadClass("io.github.mochilabs.mixer.NativeBridge")
            assertTrue(childMixerLoaderClass.classLoader === loader)
            assertTrue(childNativeBridgeClass.classLoader === loader)
            assertTrue(
                com.github.natanbc.nativeloader.NativeLibLoader::class.java.classLoader !== loader,
                "native-loader must remain in the parent classloader",
            )

            val instance = childMixerLoaderClass.getField("INSTANCE").get(null)
            // Use the default parameter bridge so defaultLoad / NativeBridge probes run inside childLoader.
            val ensureLoadedDefault = childMixerLoaderClass.getDeclaredMethod(
                "ensureLoaded\$default",
                childMixerLoaderClass,
                Boolean::class.javaPrimitiveType,
                Function0::class.java,
                Function0::class.java,
                Function0::class.java,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
            val loaded = ensureLoadedDefault.invoke(null, instance, true, null, null, null, 0b1110, null) as Boolean
            assertTrue(loaded, "MixerNativeLoader must load and resolve JNI in a child PluginClassLoader")

            val nativeAbiVersion = childNativeBridgeClass.getDeclaredMethod("nativeAbiVersion")
            assertEquals(NativeBridge.ABI_VERSION, nativeAbiVersion.invoke(null))
        }
    }
}
