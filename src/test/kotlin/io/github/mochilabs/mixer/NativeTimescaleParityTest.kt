package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter
import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import java.lang.reflect.Proxy
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.sedmelluq.discord.lavaplayer.filter.UniversalPcmAudioFilter
import org.junit.jupiter.api.Assumptions.assumeTrue

class NativeTimescaleParityTest {

    private fun dummyOutput(): UniversalPcmAudioFilter = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(UniversalPcmAudioFilter::class.java),
    ) { _, _, _ -> null } as UniversalPcmAudioFilter

    private class Collector : FloatPcmAudioFilter {
        val left = ArrayList<Float>()
        val right = ArrayList<Float>()
        override fun process(input: Array<FloatArray>, offset: Int, length: Int) {
            for (i in offset until offset + length) {
                left.add(input[0][i])
                right.add(input[minOf(1, input.size - 1)][i])
            }
        }
        override fun seekPerformed(requestedTime: Long, providedTime: Long) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    @Test
    fun `phase-aligned stereo click track has 0-sample LR skew and sub-1ms source position accuracy`() {
        assumeTrue(
            MixerNativeLoader.isTimescaleAvailable(true, true),
            "mixer_native timescale feature not loaded",
        )

        val sr = 48_000
        val totalSamples = sr * 6
        val period = sr / 2 // 120 BPM = 24,000 samples
        val input = FloatArray(totalSamples)
        val clickPositions = ArrayList<Int>()
        var p = 4800 // 100ms
        while (p + 128 < totalSamples) {
            clickPositions.add(p)
            for (k in 0 until 48) {
                input[p + k] = 0.7f * (1f - k / 48f)
            }
            p += period
        }

        for (speed in listOf(0.88, 0.94, 0.96, 1.04, 1.06, 1.12)) {
            val queue = SiphonQueue()
            val factory = SiphonFactory(
                queue,
                enableTimescale = true,
                nativeEnabled = true,
                nativeTimescaleEnabled = true,
            )
            factory.setSpeed(speed)
            val chain = factory.buildChain(null, StandardAudioDataFormats.DISCORD_PCM_S16_LE, dummyOutput())
            val filter = chain.first() as FloatPcmAudioFilter
            try {
                var pos = 0
                while (pos < totalSamples) {
                    val n = minOf(960, totalSamples - pos)
                    val slice = input.copyOfRange(pos, pos + n)
                    filter.process(arrayOf(slice, slice.copyOf()), 0, n)
                    pos += n
                }
                filter.flush()

                val out = Array(2) { FloatArray(queue.pendingSamples) }
                val read = queue.takeWithSource(queue.pendingSamples, 2, out)
                assertEquals(totalSamples * 1000L, read.sourceMilliSamples, "EOF source sum at speed=$speed")

                // Verify 0-sample L/R skew across entire stretched output
                for (i in 0 until read.outputSamples) {
                    assertEquals(out[0][i], out[1][i], "L/R skew at sample $i speed=$speed")
                }

                // Locate emitted clicks on output timeline and verify reported source position < 1ms (< 48 samples)
                val outClickIndices = ArrayList<Int>()
                var inClick = false
                for (i in 0 until read.outputSamples) {
                    val a = abs(out[0][i])
                    if (a > 0.2f && !inClick) {
                        inClick = true
                        outClickIndices.add(i)
                    } else if (a < 0.02f) {
                        inClick = false
                    }
                }
                assertEquals(clickPositions.size, outClickIndices.size, "click count mismatch at speed=$speed")

                // Re-run via SiphonQueue chunk-by-chunk source cursor at each click index
                val q2 = SiphonQueue()
                val f2 = SiphonFactory(q2, enableTimescale = true, nativeEnabled = true, nativeTimescaleEnabled = true)
                f2.setSpeed(speed)
                val c2 = f2.buildChain(null, StandardAudioDataFormats.DISCORD_PCM_S16_LE, dummyOutput())
                val flt2 = c2.first() as FloatPcmAudioFilter
                try {
                    var pos2 = 0
                    while (pos2 < totalSamples) {
                        val n = minOf(960, totalSamples - pos2)
                        val slice = input.copyOfRange(pos2, pos2 + n)
                        flt2.process(arrayOf(slice, slice.copyOf()), 0, n)
                        pos2 += n
                    }
                    flt2.flush()

                    var prevOutIdx = 0
                    var cumSourceMilli = 0L
                    val single = Array(2) { FloatArray(1) }
                    for ((idx, clickOutIdx) in outClickIndices.withIndex()) {
                        val advance = clickOutIdx - prevOutIdx
                        if (advance > 0) {
                            cumSourceMilli += q2.discard(advance).sourceMilliSamples
                        }
                        cumSourceMilli += q2.takeWithSource(1, 2, single).sourceMilliSamples
                        prevOutIdx = clickOutIdx + 1

                        val reportedSrcSamples = cumSourceMilli / 1000.0
                        val actualSrcSamples = clickPositions[idx].toDouble()
                        val errorSamples = abs(reportedSrcSamples - actualSrcSamples)
                        assertTrue(
                            errorSamples < 48.0,
                            "speed=$speed click#$idx: reported=$reportedSrcSamples actual=$actualSrcSamples err=$errorSamples samples (>= 1ms)",
                        )
                    }
                } finally {
                    c2.forEach { it.close() }
                }
            } finally {
                chain.forEach { it.close() }
            }
        }
    }

    @Test
    fun `TempoEnvelope recovery click track maintains 0-sample LR skew and sub-1ms source tracking`() {
        assumeTrue(
            MixerNativeLoader.isTimescaleAvailable(true, true),
            "mixer_native timescale feature not loaded",
        )

        val sr = 48_000
        val totalSamples = sr * 4
        val period = sr / 2
        val input = FloatArray(totalSamples)
        val clickPositions = ArrayList<Int>()
        var p = 4800
        while (p + 128 < totalSamples) {
            clickPositions.add(p)
            for (k in 0 until 48) {
                input[p + k] = 0.7f * (1f - k / 48f)
            }
            p += period
        }

        val queue = SiphonQueue()
        val factory = SiphonFactory(queue, enableTimescale = true, nativeEnabled = true, nativeTimescaleEnabled = true)
        factory.configureTempo(0.94, 48_000L, 48_000L)
        val chain = factory.buildChain(null, StandardAudioDataFormats.DISCORD_PCM_S16_LE, dummyOutput())
        val filter = chain.first() as FloatPcmAudioFilter
        try {
            var pos = 0
            while (pos < totalSamples) {
                val n = minOf(960, totalSamples - pos)
                val slice = input.copyOfRange(pos, pos + n)
                filter.process(arrayOf(slice, slice.copyOf()), 0, n)
                pos += n
            }
            filter.flush()

            var cumOut = 0
            var cumSrcMilli = 0L
            var inClick = false
            var clickIdx = 0
            val one = Array(2) { FloatArray(1) }
            val totalAvail = queue.pendingSamples
            for (i in 0 until totalAvail) {
                val r = queue.takeWithSource(1, 2, one)
                assertEquals(one[0][0], one[1][0], "L/R skew during TempoEnvelope at sample $i")
                cumOut++
                cumSrcMilli += r.sourceMilliSamples
                val a = abs(one[0][0])
                if (a > 0.2f && !inClick) {
                    inClick = true
                    val errSamples = abs(cumSrcMilli / 1000.0 - clickPositions[clickIdx])
                    assertTrue(
                        errSamples < 48.0,
                        "TempoEnvelope click#$clickIdx err=$errSamples samples",
                    )
                    clickIdx++
                } else if (a < 0.02f) {
                    inClick = false
                }
            }
            assertEquals(clickPositions.size, clickIdx)
            assertEquals(totalSamples * 1000L, cumSrcMilli)
        } finally {
            chain.forEach { it.close() }
        }
    }

    @Test
    fun `reported source position is the audible source sample for noise`() {
        assumeTrue(
            MixerNativeLoader.isTimescaleAvailable(true, true),
            "mixer_native timescale feature not loaded",
        )

        // At 48 kHz each 256-sample hop starts where one frame has full weight, so the PCM there
        // is exactly the source sample the queue's cursor must name. Clicks cannot show this:
        // only broadband audio makes WSOLA splice backward.
        val hop = 256
        val random = java.util.Random(7)
        val input = FloatArray(48_000 * 4) { (random.nextFloat() - 0.5f) * 0.6f }
        for (speed in listOf(0.94, 0.97, 1.03, 1.06)) {
            val queue = SiphonQueue()
            val factory = SiphonFactory(queue, enableTimescale = true)
            factory.setSpeed(speed)
            val chain = factory.buildChain(null, StandardAudioDataFormats.DISCORD_PCM_S16_LE, dummyOutput())
            val filter = chain.first() as FloatPcmAudioFilter
            try {
                var pos = 0
                while (pos < input.size) {
                    val n = minOf(960, input.size - pos)
                    filter.process(arrayOf(input, input), pos, n)
                    pos += n
                }
                assertFalse(factory.nativeFailed)
                val out = Array(2) { FloatArray(hop) }
                var source = 0L
                var wentBack = false
                while (queue.pendingSamples >= hop) {
                    val read = queue.takeWithSource(hop, 2, out)
                    assertEquals(0L, source % 1000L)
                    assertEquals(input[(source / 1000L).toInt()], out[0][0], 1e-6f, "speed=$speed source=$source")
                    source += read.sourceMilliSamples
                    wentBack = wentBack || read.sourceMilliSamples < 0
                }
                assertTrue(wentBack, "speed=$speed: no backward splice was exercised")
            } finally {
                chain.forEach { it.close() }
            }
        }
    }

    @Test
    fun `440Hz and 110Hz sine pitch accuracy, OLA continuity, and low-end phase coherence`() {
        assumeTrue(
            MixerNativeLoader.isTimescaleAvailable(true, true),
            "mixer_native timescale feature not loaded",
        )

        val sr = 48_000
        val len = sr * 2
        for (freq in listOf(110.0, 440.0)) {
            val input = FloatArray(len) { i -> (0.5 * sin(2.0 * PI * freq * i / sr)).toFloat() }
            for (speed in listOf(0.94, 1.06)) {
                val out = Collector()
                val filter = assertNotNull(NativeTimescaleFilter.createOrNull(out, 2, sr))
                try {
                    filter.setSpeed(speed)
                    var pos = 0
                    while (pos < len) {
                        val n = minOf(960, len - pos)
                        filter.process(arrayOf(input, input), pos, n)
                        pos += n
                    }
                    filter.flush()

                    val start = sr / 4
                    val end = start + sr
                    val crossings = (start + 1 until end).count { out.left[it - 1] <= 0f && out.left[it] > 0f }
                    assertTrue(
                        abs(crossings - freq) <= 0.5 + 1.0, // integer cycle count in 1s window within <= ±0.5 Hz + 1 edge
                        "freq=$freq speed=$speed crossings=$crossings",
                    )
                    // Verify exact fractional frequency via zero-crossing period span
                    val firstZero = (start + 1 until end).first { out.left[it - 1] <= 0f && out.left[it] > 0f }
                    val lastZero = (end - 1 downTo start + 1).first { out.left[it - 1] <= 0f && out.left[it] > 0f }
                    val spanCrossings = (firstZero + 1..lastZero).count { out.left[it - 1] <= 0f && out.left[it] > 0f }
                    val measuredHz = spanCrossings.toDouble() * sr / (lastZero - firstZero)
                    assertTrue(
                        abs(measuredHz - freq) <= 0.5,
                        "freq=$freq speed=$speed measuredHz=$measuredHz",
                    )

                    val maxJump = (start + 1 until end).maxOf { abs(out.left[it] - out.left[it - 1]) }
                    assertTrue(maxJump < 0.05f, "freq=$freq speed=$speed maxJump=$maxJump")

                    // Low-end phase coherence: RMS preserved (no phase cancellation) and L==R
                    var sumSq = 0.0
                    for (i in start until end) {
                        assertEquals(out.left[i], out.right[i])
                        sumSq += out.left[i] * out.left[i]
                    }
                    val rms = sqrt(sumSq / sr)
                    val expectedRms = 0.5 / sqrt(2.0)
                    assertTrue(rms > expectedRms * 0.95, "freq=$freq speed=$speed rms=$rms vs $expectedRms")
                } finally {
                    filter.close()
                }
            }
        }
    }

    @Test
    fun `mono input replication, oversized chunking over 4096, and zero-padding flush`() {
        assumeTrue(
            MixerNativeLoader.isTimescaleAvailable(true, true),
            "mixer_native timescale feature not loaded",
        )

        val sr = 48_000
        val len = 10_000 // > MAX_IN_FRAMES (4096)
        val mono = FloatArray(len) { i -> (0.4 * sin(2.0 * PI * 330.0 * i / sr)).toFloat() }
        val out = Collector()
        val filter = assertNotNull(NativeTimescaleFilter.createOrNull(out, 2, sr))
        try {
            filter.setSpeed(0.92)
            filter.process(arrayOf(mono), 0, len)
            filter.flush()
            assertTrue(out.left.isNotEmpty())
            assertEquals(out.left.size, out.right.size)
            for (i in out.left.indices) {
                assertEquals(out.left[i], out.right[i])
            }
        } finally {
            filter.close()
        }

        // Flush without silence padding: short non-silent ramp preserves exact total input source samples
        val q = SiphonQueue()
        val factory = SiphonFactory(q, enableTimescale = true, nativeEnabled = true, nativeTimescaleEnabled = true)
        factory.setSpeed(0.94)
        val chain = factory.buildChain(null, StandardAudioDataFormats.DISCORD_PCM_S16_LE, dummyOutput())
        val f = chain.first() as FloatPcmAudioFilter
        try {
            val shortLen = 3000
            val ramp = FloatArray(shortLen) { 0.5f }
            f.process(arrayOf(ramp, ramp.copyOf()), 0, shortLen)
            f.flush()
            val taken = Array(2) { FloatArray(q.pendingSamples) }
            val r = q.takeWithSource(q.pendingSamples, 2, taken)
            assertEquals(shortLen * 1000L, r.sourceMilliSamples)
            // No trailing zero-padded frames emitted at EOF
            assertTrue(taken[0].takeLast(200).all { it > 0.25f }, "flush padded silence at EOF")
        } finally {
            chain.forEach { it.close() }
        }
    }

    @Test
    fun `mid-stream native failure preserves already-queued SiphonQueue spans and switches to Tier 3 passthrough`() {
        assumeTrue(
            MixerNativeLoader.isTimescaleAvailable(true, true),
            "mixer_native timescale feature not loaded",
        )

        val queue = SiphonQueue()
        val siphonFilter = SiphonFilter(listOf(queue), downstream = null)
        var capturedNative: NativeTimescaleFilter? = null
        val stretcher = TempoStretcher(
            downstream = siphonFilter,
            channels = 2,
            sampleRate = 48_000,
            initialSpeed = 0.94,
            timescaleFactory = { ds, ch, sr ->
                assertNotNull(NativeTimescaleFilter.createOrNull(ds, ch, sr)).also { capturedNative = it }
            },
        )
        try {
            val chunk = Array(2) { FloatArray(1920) { 0.3f } }
            stretcher.process(chunk, 0, 1920)
            assertFalse(stretcher.nativeFailed)
            val queuedBefore = queue.pendingSamples
            assertTrue(queuedBefore > 0, "native filter must emit stretched frames before injected error")

            // Inject mid-stream error on the active native instance
            capturedNative!!.injectErrorForTest = NativeError.INTERNAL.code
            val rawTail = Array(2) { FloatArray(480) { 0.77f } }
            stretcher.process(rawTail, 0, 480)

            assertTrue(stretcher.nativeFailed, "mid-stream error must trip nativeFailed")
            assertEquals(1.0, stretcher.effectiveSpeed)

            // Prior queued spans retain their stretched source progress; tail gets 1.0x passthrough progress
            val firstRead = queue.takeWithSource(queuedBefore, 2, Array(2) { FloatArray(queuedBefore) })
            assertEquals(queuedBefore, firstRead.outputSamples)
            // 1920 input samples minus lookahead (~896) at 0.94x has strictly < outputSamples source progress
            assertTrue(firstRead.sourceMilliSamples < queuedBefore * 1000L, "stretched span source progress corrupted")

            val tailOut = Array(2) { FloatArray(480) }
            val tailRead = queue.takeWithSource(480, 2, tailOut)
            assertEquals(480, tailRead.outputSamples)
            assertEquals(480_000L, tailRead.sourceMilliSamples)
            assertContentEquals(rawTail[0], tailOut[0])
        } finally {
            stretcher.close()
        }
    }

    @Test
    fun `Tier 2 LinkedTimescaleFilter fallback works when nativeTimescaleEnabled is false`() {
        val queue = SiphonQueue()
        val factory = SiphonFactory(
            queue,
            enableTimescale = true,
            nativeEnabled = true,
            nativeTimescaleEnabled = false,
        )
        factory.setSpeed(0.95)
        val chain = factory.buildChain(null, StandardAudioDataFormats.DISCORD_PCM_S16_LE, dummyOutput())
        val filter = chain.first() as FloatPcmAudioFilter
        try {
            val sr = 48_000
            val sine = FloatArray(sr) { i -> (0.4 * sin(2.0 * PI * 220.0 * i / sr)).toFloat() }
            var pos = 0
            while (pos < sr) {
                val n = minOf(960, sr - pos)
                filter.process(arrayOf(sine, sine.copyOf()), pos, n)
                pos += n
            }
            assertFalse(factory.nativeFailed)
            assertEquals(0.95, factory.effectiveSpeed, 1e-6)
            assertTrue(queue.pendingSamples > 0)
        } finally {
            chain.forEach { it.close() }
        }
    }
}
