package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.sin

/**
 * Opt-in timescale DSP benchmark comparing `LinkedTimescaleFilter` (lavadsp SoundTouch)
 * vs `NativeTimescaleFilter` (Rust multichannel SIMD WSOLA).
 * Run via: `./gradlew timescaleBenchmark -PbuildNative=true`
 */
object TimescaleBenchmark {
    private const val SAMPLE_RATE = 48_000
    private const val CHUNK = 960 // 20 ms at 48 kHz
    private const val WARMUP_ITERS = 200
    private const val MEASURE_ITERS = 2_000

    private object Sink : FloatPcmAudioFilter {
        @Volatile var sinkSum = 0.0
        override fun process(input: Array<FloatArray>, offset: Int, length: Int) {
            if (length > 0) sinkSum += input[0][offset]
        }
        override fun seekPerformed(requestedTime: Long, providedTime: Long) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    private data class Result(val label: String, val p50Ns: Long, val p99Ns: Long, val allocBytesPerChunk: Long)

    private fun bench(label: String, create: () -> TimescaleControlFilter): Result {
        val filter = create()
        filter.setSpeed(0.94)
        val audio = arrayOf(
            FloatArray(CHUNK) { (0.3 * sin(2 * PI * 440.0 * it / SAMPLE_RATE) + 0.2 * sin(2 * PI * 110.0 * it / SAMPLE_RATE)).toFloat() },
            FloatArray(CHUNK) { (0.3 * sin(2 * PI * 440.0 * it / SAMPLE_RATE) - 0.1 * sin(2 * PI * 220.0 * it / SAMPLE_RATE)).toFloat() },
        )

        try {
            repeat(WARMUP_ITERS) {
                filter.process(audio, 0, CHUNK)
            }

            val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
            val tid = Thread.currentThread().id
            val allocSupported = bean?.isThreadAllocatedMemorySupported == true && bean.isThreadAllocatedMemoryEnabled

            val times = LongArray(MEASURE_ITERS)
            val allocBefore = if (allocSupported) bean!!.getThreadAllocatedBytes(tid) else 0L
            for (i in 0 until MEASURE_ITERS) {
                val t0 = System.nanoTime()
                filter.process(audio, 0, CHUNK)
                times[i] = System.nanoTime() - t0
            }
            val allocAfter = if (allocSupported) bean!!.getThreadAllocatedBytes(tid) else 0L
            times.sort()
            val p50 = times[MEASURE_ITERS / 2]
            val p99 = times[(MEASURE_ITERS * 99) / 100]
            val allocPerChunk = if (allocSupported) (allocAfter - allocBefore) / MEASURE_ITERS else -1L
            return Result(label, p50, p99, allocPerChunk)
        } finally {
            filter.close()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        check(MixerNativeLoader.isTimescaleAvailable(true, true)) {
            "mixer_native timescale feature is not loaded; run with -PbuildNative=true"
        }
        val linked = bench("LinkedTimescaleFilter (SoundTouch)") { LinkedTimescaleFilter(Sink, 2, SAMPLE_RATE) }
        val native = bench("NativeTimescaleFilter (Rust WSOLA)") { NativeTimescaleFilter.createOrNull(Sink, 2, SAMPLE_RATE)!! }
        for (r in listOf(linked, native)) {
            val pct = r.p50Ns.toDouble() / 20_000_000.0 * 100.0
            println(
                String.format(
                    "%-36s p50=%9d ns (%5.2f%% of 20ms)  p99=%9d ns  alloc=%d B/chunk",
                    r.label, r.p50Ns, pct, r.p99Ns, r.allocBytesPerChunk,
                ),
            )
        }
        val speedup = linked.p50Ns.toDouble() / native.p50Ns.toDouble()
        println(String.format("Speedup (p50): %.2fx", speedup))
    }
}
