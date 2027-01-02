package io.github.mochilabs.mixer

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeLogTest {
    private val logger = LoggerFactory.getLogger(NativeLog::class.java) as Logger
    private val previousLevel = logger.level
    private val appender = ListAppender<ILoggingEvent>()
    private val originalEnabled = System.getProperty(MixerNativeLoader.PROP_ENABLED)

    @BeforeEach
    fun setUp() {
        System.clearProperty(MixerNativeLoader.PROP_ENABLED)
        MixerNativeLoader.resetForTest()
        logger.level = Level.INFO
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun tearDown() {
        logger.detachAppender(appender)
        logger.level = previousLevel
        MixerNativeLoader.resetForTest()
        if (originalEnabled != null) System.setProperty(MixerNativeLoader.PROP_ENABLED, originalEnabled)
    }

    private fun lines(level: Level) = appender.list.filter { it.level == level }.map { it.formattedMessage }

    private fun loadFake(features: Int = 7) = MixerNativeLoader.ensureLoaded(
        loaderAction = {},
        abiProbe = { NativeBridge.ABI_VERSION },
        featuresProbe = { features },
    )

    @Test
    fun `each key is throttled on its own and reports what it held back`() {
        var now = 0L
        val throttle = LogThrottle(60_000L) { now }
        assertEquals(0, throttle.admit("a"))
        assertNull(throttle.admit("a"))
        assertNull(throttle.admit("a"))
        assertEquals(0, throttle.admit("b"), "a different problem must not be hidden")
        now = 60_000L
        assertEquals(2, throttle.admit("a"))
        now = 120_000L
        assertEquals(0, throttle.admit("a"))
    }

    @Test
    fun `a panic logs its cause and the global switch-off`() {
        NativeLog.warn("spatial.process", "FocusStage failed")
        MixerNativeLoader.disableGlobally("spatial_panic:FocusStage")
        MixerNativeLoader.disableGlobally("spatial_panic:FocusStage")
        assertEquals(1, lines(Level.WARN).size)
        assertEquals(1, lines(Level.ERROR).size)
        assertTrue("spatial_panic:FocusStage" in lines(Level.ERROR).single())
    }

    @Test
    fun `a missing library is one warning without a stack trace`() {
        MixerNativeLoader.ensureLoaded(loaderAction = { throw UnsatisfiedLinkError("no binary") })
        MixerNativeLoader.logStatus(MixerConfig())
        val event = appender.list.single()
        assertEquals(Level.WARN, event.level)
        assertNull(event.throwableProxy)
        assertTrue("no binary" in event.formattedMessage && System.getProperty("os.arch") in event.formattedMessage)
    }

    @Test
    fun `startup status names the implementation of every module and why`() {
        loadFake(NativeBridge.FEATURE_SPATIAL or NativeBridge.FEATURE_ANALYSIS)
        MixerNativeLoader.logStatus(MixerConfig().apply { nativeAnalysisEnabled = false })
        assertEquals(
            "mixer_native: spatial=native, analysis=kotlin (mixer.nativeAnalysisEnabled=false), timescale=kotlin (not in this build)",
            lines(Level.INFO).last(),
        )
    }

    @Test
    fun `startup status says when the library is turned off`() {
        MixerNativeLoader.logStatus(MixerConfig().apply { nativeEnabled = false })
        assertTrue("mixer.nativeEnabled=false" in lines(Level.INFO).single())
    }

    @Test
    fun `invalid input audio is reported with its guild and does not stop the native stage`() {
        assumeTrue(originalEnabled != "false" && MixerNativeLoader.isSpatialAvailable(true, true), "mixer_native not loaded")
        val stage = NativeFocusStage.createOrFallback(FocusPreset.FOCUS, true, guildId = 42L)
        try {
            repeat(5) {
                val l = FloatArray(960) { 0.1f }
                l[3] = Float.NaN
                val r = FloatArray(960) { 0.1f }
                stage.process(l, r, 0, 960, 0.7f, 0.7f)
                assertTrue(l.all { it.isFinite() } && r.all { it.isFinite() })
            }
            val warning = lines(Level.WARN).single()
            assertTrue("NaN" in warning && "guild 42" in warning, warning)
        } finally {
            stage.close()
        }
    }
}
