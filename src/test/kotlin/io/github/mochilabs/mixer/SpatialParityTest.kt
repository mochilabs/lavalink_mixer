package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpatialParityTest {

    private fun requireNativeSpatial() {
        assumeTrue(
            MixerNativeLoader.isSpatialAvailable(configEnabled = true, spatialEnabled = true),
            "Native spatial DSP unavailable (run with -PbuildNative=true without -Dmixer.native.enabled=false)",
        )
    }

    private fun pinkNoise(seed: Long, n: Int, amp: Float): FloatArray {
        val rnd = java.util.Random(seed)
        var a = 0.0
        var b = 0.0
        var c = 0.0
        return FloatArray(n) {
            val w = rnd.nextGaussian()
            a = 0.99765 * a + w * 0.0990460
            b = 0.96300 * b + w * 0.2965164
            c = 0.57000 * c + w * 1.0526913
            (amp * (a + b + c + w * 0.1848)).toFloat()
        }
    }

    private fun whiteNoise(seed: Long, n: Int, amp: Float): FloatArray {
        val rnd = java.util.Random(seed)
        return FloatArray(n) { (rnd.nextGaussian() * amp).toFloat() }
    }

    private fun syntheticMix(n: Int, scale: Float = 0.12f): Array<FloatArray> {
        val center = pinkNoise(101L, n, scale)
        val sideL = pinkNoise(102L, n, scale * 0.45f)
        val sideR = pinkNoise(103L, n, scale * 0.45f)
        val l = FloatArray(n)
        val r = FloatArray(n)
        for (i in 0 until n) {
            val env = 0.55f + 0.45f * sin(2.0 * PI * 0.8 * i / 48_000.0).toFloat()
            val bass = 0.25f * scale * sin(2.0 * PI * 55.0 * i / 48_000.0).toFloat()
            val lead = 0.20f * scale * sin(2.0 * PI * 1400.0 * i / 48_000.0).toFloat()
            l[i] = (center[i] + sideL[i] + lead) * env + bass
            r[i] = (center[i] + sideR[i] + 0.4f * lead) * env + bass
        }
        return arrayOf(l, r)
    }

    private fun wav(channels: Array<FloatArray>, rate: Int = 48_000): ByteArray {
        val w = 4
        val fmt = 40
        val data = channels[0].size * channels.size * w
        val b = ByteBuffer.allocate(28 + fmt + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(20 + fmt + data).put("WAVEfmt ".toByteArray()).putInt(fmt)
        b.putShort(0xFFFE.toShort()).putShort(channels.size.toShort()).putInt(rate)
        b.putInt(rate * channels.size * w).putShort((channels.size * w).toShort()).putShort(32.toShort())
        b.putShort(22).putShort(32.toShort()).putInt(0).putShort(3.toShort()).put(ByteArray(14))
        b.put("data".toByteArray()).putInt(data)
        for (i in channels[0].indices) for (c in channels) b.putFloat(c[i])
        return b.array()
    }

    private fun heSuViSet(samples: Int = 4000): HrirSet {
        val ch = Array(14) { c ->
            val near = c in setOf(0, 2, 4, 6, 7, 9, 11, 13)
            val tail = whiteNoise(50L + c, samples, 0.01f)
            FloatArray(samples) { i ->
                tail[i] * (1f - i.toFloat() / samples) + if (i == (if (near) 20 else 50)) (if (near) 0.6f else 0.3f) else 0f
            }
        }
        return HrirSet.load(wav(ch))
    }

    private fun surround10Set(samples: Int = 2400): HrirSet {
        val ch = Array(10) { c ->
            val tail = whiteNoise(80L + c, samples, 0.008f)
            FloatArray(samples) { i ->
                tail[i] * (1f - i.toFloat() / samples) + if (i == 16 + (c % 2) * 18) 0.5f else 0f
            }
        }
        return HrirSet.load(wav(ch))
    }

    private fun stereo4Set(): HrirSet {
        val ch = Array(4) { c ->
            val tail = whiteNoise(90L + c, 1400, 0.01f)
            FloatArray(1400) { i ->
                val direct = if (c == 0 || c == 3) 0.55f else 0.15f
                tail[i] * (1f - i / 1400f) + if (i == 12 + (c % 2) * 10) direct else 0f
            }
        }
        return HrirSet.load(wav(ch))
    }

    private fun runChunks(processor: SpatialProcessor, src: Array<FloatArray>, chunkSizes: IntArray): Array<FloatArray> {
        val l = src[0].copyOf()
        val r = src[1].copyOf()
        val audio = arrayOf(l, r)
        var off = 0
        var idx = 0
        while (off < l.size) {
            val len = minOf(chunkSizes[idx % chunkSizes.size], l.size - off)
            processor.process(audio, off, len, null)
            off += len
            idx++
        }
        return audio
    }

    private fun rmsErrorDb(ref: Array<FloatArray>, got: Array<FloatArray>, fromSample: Int = 0): Double {
        var sumSq = 0.0
        var count = 0L
        for (c in 0..1) {
            val a = ref[c]
            val b = got[c]
            for (i in fromSample until a.size) {
                val d = a[i].toDouble() - b[i].toDouble()
                sumSq += d * d
                count++
            }
        }
        val rms = sqrt(sumSq / count)
        return if (rms <= 1e-12) -240.0 else 20.0 * log10(rms)
    }

    /** Compares spectral peak magnitude envelopes (4096-pt Hann FFT frames) in dB. */
    private fun maxSpectralPeakDiffDb(ref: Array<FloatArray>, got: Array<FloatArray>): Double {
        val fftSize = 4096
        val fft = RealFft(fftSize)
        val reA = FloatArray(fftSize)
        val imA = FloatArray(fftSize)
        val reB = FloatArray(fftSize)
        val imB = FloatArray(fftSize)
        val magA = FloatArray(fftSize / 2)
        val magB = FloatArray(fftSize / 2)
        val hop = 2048
        var worstDiffDb = 0.0
        for (c in 0..1) {
            var pos = 0
            while (pos + fftSize <= ref[c].size) {
                for (i in 0 until fftSize) {
                    val w = fft.hannWindow[i]
                    reA[i] = ref[c][pos + i] * w
                    reB[i] = got[c][pos + i] * w
                }
                imA.fill(0f)
                imB.fill(0f)
                fft.transform(reA, imA)
                fft.transform(reB, imB)
                fft.magnitudes(reA, imA, magA)
                fft.magnitudes(reB, imB, magB)
                var peakA = 0f
                var peakB = 0f
                for (k in 1 until fftSize / 2) {
                    if (magA[k] > peakA) peakA = magA[k]
                    if (magB[k] > peakB) peakB = magB[k]
                }
                if (peakA > 1e-3f && peakB > 1e-3f) {
                    val diff = abs(20.0 * log10(peakA.toDouble() / peakB.toDouble()))
                    worstDiffDb = max(worstDiffDb, diff)
                }
                pos += hop
            }
        }
        return worstDiffDb
    }

    private fun assertParity(label: String, ref: Array<FloatArray>, got: Array<FloatArray>) {
        for (c in 0..1) {
            assertTrue(got[c].all { it.isFinite() }, "$label produced non-finite samples")
        }
        val errDb = rmsErrorDb(ref, got)
        val peakDiffDb = maxSpectralPeakDiffDb(ref, got)
        assertTrue(errDb < -80.0, "$label RMS error $errDb dBFS >= -80 dBFS")
        assertTrue(peakDiffDb < 0.05, "$label spectral peak diff $peakDiffDb dB >= 0.05 dB")
    }

    @Test
    fun `FocusStage matches Kotlin within -80 dBFS across presets, tone, signals, and chunk sizes`() {
        requireNativeSpatial()

        val nImpulse = 48_000
        val impulse = arrayOf(FloatArray(nImpulse).also { it[0] = 0.8f }, FloatArray(nImpulse).also { it[0] = 0.6f })
        val white = arrayOf(whiteNoise(1L, 48_000 * 2, 0.1f), whiteNoise(2L, 48_000 * 2, 0.1f))
        val multiSine = Array(2) { c ->
            FloatArray(48_000 * 3) { i ->
                val t = i / 48_000.0
                val phase = if (c == 0) 0.0 else 0.4
                (0.45 * sin(2 * PI * 50 * t) + 0.40 * sin(2 * PI * 440 * t + phase) + 0.35 * sin(2 * PI * 3000 * t)).toFloat()
            }
        }
        val mix10s = syntheticMix(48_000 * 10)
        val edgeChunks = intArrayOf(1, 137, 511, 512, 960, 1024, 1920)

        for (preset in FocusPreset.entries) {
            for (tone in listOf(true, false)) {
                for ((name, sig) in listOf("impulse" to impulse, "white" to white, "multiSine" to multiSine)) {
                    val kt = SpatialProcessor(true, 0.7f, preset, tone, nativeEnabled = false, nativeSpatialEnabled = false)
                    val rs = SpatialProcessor(true, 0.7f, preset, tone, nativeEnabled = true, nativeSpatialEnabled = true)
                    try {
                        val ref = runChunks(kt, sig, intArrayOf(960))
                        val got = runChunks(rs, sig, intArrayOf(960))
                        assertParity("Focus(${preset.wireName},tone=$tone,$name)", ref, got)
                    } finally {
                        kt.close()
                        rs.close()
                    }
                }
                val ktMix = SpatialProcessor(true, 0.85f, preset, tone, nativeEnabled = false, nativeSpatialEnabled = false)
                val rsMix = SpatialProcessor(true, 0.85f, preset, tone, nativeEnabled = true, nativeSpatialEnabled = true)
                try {
                    val ref = runChunks(ktMix, mix10s, edgeChunks)
                    val got = runChunks(rsMix, mix10s, edgeChunks)
                    assertParity("Focus(${preset.wireName},tone=$tone,10s-mix-edge)", ref, got)
                } finally {
                    ktMix.close()
                    rsMix.close()
                }
            }
        }
    }

    @Test
    fun `HrirStage matches Kotlin within -80 dBFS for 4ch, 10ch, and 14ch HeSuVi sets`() {
        requireNativeSpatial()

        val sets = listOf(
            "4ch" to stereo4Set(),
            "10ch" to surround10Set(),
            "14ch-HeSuVi" to heSuViSet(),
        )
        val mix10s = syntheticMix(48_000 * 10)
        val edgeChunks = intArrayOf(1, 137, 511, 512, 960, 1024, 1920)
        val white = arrayOf(whiteNoise(11L, 48_000 * 2, 0.1f), whiteNoise(12L, 48_000 * 2, 0.1f))

        for ((label, set) in sets) {
            for ((sigName, sig, chunks) in listOf(
                Triple("white", white, intArrayOf(960)),
                Triple("10s-mix-edge", mix10s, edgeChunks),
            )) {
                val kt = SpatialProcessor(true, 0.7f, set, true, nativeEnabled = false, nativeSpatialEnabled = false)
                val rs = SpatialProcessor(true, 0.7f, set, true, nativeEnabled = true, nativeSpatialEnabled = true)
                try {
                    val ref = runChunks(kt, sig, chunks)
                    val got = runChunks(rs, sig, chunks)
                    assertParity("Hrir($label,$sigName)", ref, got)
                } finally {
                    kt.close()
                    rs.close()
                }
            }
        }
    }

    @Test
    fun `preset switching, tone toggling, and reset match Kotlin`() {
        requireNativeSpatial()

        val set = heSuViSet(2000)
        val total = 960 * 120
        val src = syntheticMix(total)

        fun drive(native: Boolean): Array<FloatArray> {
            val p = SpatialProcessor(true, 0.7f, FocusPreset.FOCUS, true, nativeEnabled = native, nativeSpatialEnabled = native)
            val out = arrayOf(src[0].copyOf(), src[1].copyOf())
            try {
                for (k in 0 until 120) {
                    when (k) {
                        20 -> p.use(FocusPreset.VOCAL, false)
                        45 -> p.use(set, true)
                        75 -> p.use(FocusPreset.WIDE, true)
                        95 -> p.configure(false, 0.7f)
                        108 -> p.configure(true, 0.9f)
                    }
                    p.process(out, k * 960, 960, null)
                }
            } finally {
                p.close()
            }
            return out
        }

        val ref = drive(false)
        val got = drive(true)
        assertParity("hot-swap-sequence", ref, got)

        // Direct reset() parity on NativeFocusStage and NativeHrirStage.
        val focusKt = FocusStage(FocusPreset.FOCUS, true)
        val focusRs = NativeFocusStage.createOrFallback(FocusPreset.FOCUS, true)
        val hrirKt = HrirStage(set)
        val hrirRs = NativeHrirStage.createOrFallback(set)
        try {
            val chunk = syntheticMix(960 * 10)
            for ((kt, rs, tag) in listOf(
                Triple(focusKt, focusRs, "reset-focus"),
                Triple(hrirKt, hrirRs, "reset-hrir"),
            )) {
                val a = arrayOf(chunk[0].copyOf(), chunk[1].copyOf())
                val b = arrayOf(chunk[0].copyOf(), chunk[1].copyOf())
                for (k in 0 until 5) {
                    kt.process(a[0], a[1], k * 960, 960, 0.7f, 0.7f)
                    rs.process(b[0], b[1], k * 960, 960, 0.7f, 0.7f)
                }
                kt.reset()
                rs.reset()
                for (k in 5 until 10) {
                    kt.process(a[0], a[1], k * 960, 960, 0.7f, 0.7f)
                    rs.process(b[0], b[1], k * 960, 960, 0.7f, 0.7f)
                }
                assertParity(tag, a, b)
            }
        } finally {
            focusKt.close()
            focusRs.close()
            hrirKt.close()
            hrirRs.close()
        }
    }

    @Test
    fun `concurrent use, process, and GuildMixer destroy race safely without UAF or leaks`() {
        requireNativeSpatial()

        val set = surround10Set(1600)
        val pool = Executors.newFixedThreadPool(4)
        val manager = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(AudioPlayerManager::class.java),
        ) { _, _, _ -> throw UnsupportedOperationException("not needed") } as AudioPlayerManager

        try {
            repeat(60) { iter ->
                val p = SpatialProcessor(true, 0.7f, FocusPreset.FOCUS, true, nativeEnabled = true, nativeSpatialEnabled = true)
                val failed = AtomicBoolean(false)
                val start = CountDownLatch(1)
                val audioFuture = pool.submit {
                    start.await()
                    val buf = arrayOf(pinkNoise(iter.toLong(), 960, 0.1f), pinkNoise(iter + 1L, 960, 0.1f))
                    repeat(50) {
                        try {
                            p.process(buf, 0, 960, null)
                        } catch (_: Throwable) {
                            failed.set(true)
                        }
                    }
                }
                val ctrlFuture = pool.submit {
                    start.await()
                    repeat(15) { step ->
                        when (step % 4) {
                            0 -> p.use(FocusPreset.VOCAL, false)
                            1 -> p.use(set, true)
                            2 -> p.use(FocusPreset.WIDE, true)
                            3 -> p.use(null, true)
                        }
                        Thread.yield()
                    }
                    p.close()
                }
                start.countDown()
                audioFuture.get(5, TimeUnit.SECONDS)
                ctrlFuture.get(5, TimeUnit.SECONDS)
                p.close()
                assertEquals(false, failed.get())
            }

            // Verify GuildMixer.destroy() closes spatial cleanly.
            val gm = GuildMixer(4242L, manager, MixerConfig(), Executors.newSingleThreadExecutor())
            gm.updateSpatial(true, 0.7f, HrtfLibrary.Selection("focus", FocusPreset.FOCUS), true)
            gm.spatial.process(arrayOf(FloatArray(960) { 0.1f }, FloatArray(960) { 0.1f }), 0, 960, null)
            gm.destroy()
            // Processing after destroy is a safe no-op.
            val post = arrayOf(FloatArray(960) { 0.25f }, FloatArray(960) { -0.25f })
            gm.spatial.process(post, 0, 960, null)
            assertEquals(0.25f, post[0][0])
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `native process failure falls back seamlessly to Kotlin without dropping audio`() {
        requireNativeSpatial()

        val stage = NativeFocusStage.createOrFallback(FocusPreset.FOCUS, true) as NativeFocusStage
        try {
            // Verify Rust JNI boundary rejects undersized DirectByteBuffer safely without crashing.
            val tiny = DirectFloatBuffer(4)
            val err = stage.processDirectForTest(tiny, 960)
            assertEquals(NativeError.BUFFER_TOO_SMALL.code, err)

            // Verify runtime failure trips fallback cleanly and Kotlin FocusStage continues rendering.
            stage.simulateNativeFailureForTest(NativeError.INTERNAL.code)
            val l = FloatArray(960) { 0.2f * sin(2 * PI * 440 * it / 48_000).toFloat() }
            val r = l.copyOf()
            stage.process(l, r, 0, 960, 0.7f, 0.7f)
            assertTrue(l.all { it.isFinite() } && r.all { it.isFinite() })
            repeat(4) {
                val l2 = FloatArray(960) { 0.2f * sin(2 * PI * 440 * it / 48_000).toFloat() }
                val r2 = l2.copyOf()
                stage.process(l2, r2, 0, 960, 0.7f, 0.7f)
                if (it == 3) assertTrue(l2.any { s -> abs(s) > 1e-4f })
            }
        } finally {
            stage.close()
        }
    }
}
