package io.github.mochilabs.mixer

import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Opt-in spatial DSP benchmark comparing Kotlin vs Rust native across simulated guild counts.
 * Run via: `./gradlew spatialBenchmark -PbuildNative=true`
 */
object SpatialBenchmark {
    private const val CHUNK = 960 // 20 ms at 48 kHz
    private const val CHUNKS_PER_SEC = 50
    private const val WARMUP_ITERS = 300
    private const val MEASURE_ITERS = 2_000

    private fun makeHeSuVi48Partitions(): HrirSet {
        // ~24,000 samples (0.5s) -> 47-48 partitions of 512 samples
        val samples = 24_000
        val rnd = java.util.Random(7L)
        val channels = Array(14) { c ->
            FloatArray(samples) { i ->
                (rnd.nextGaussian() * 0.004 * (1.0 - i.toDouble() / samples)).toFloat() +
                    if (i == 20 + (c % 2) * 20) 0.5f else 0f
            }
        }
        val w = 4
        val fmt = 40
        val data = samples * channels.size * w
        val b = ByteBuffer.allocate(28 + fmt + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(20 + fmt + data).put("WAVEfmt ".toByteArray()).putInt(fmt)
        b.putShort(0xFFFE.toShort()).putShort(channels.size.toShort()).putInt(48_000)
        b.putInt(48_000 * channels.size * w).putShort((channels.size * w).toShort()).putShort(32.toShort())
        b.putShort(22).putShort(32.toShort()).putInt(0).putShort(3.toShort()).put(ByteArray(14))
        b.put("data".toByteArray()).putInt(data)
        for (i in 0 until samples) for (c in channels) b.putFloat(c[i])
        return HrirSet.load(b.array())
    }

    private data class Result(val label: String, val p50Ns: Long, val p99Ns: Long, val allocBytesPerChunk: Long)

    private fun bench(label: String, guilds: Int, makeStage: () -> SpatialProcessor): Result {
        val stages = Array(guilds) { makeStage() }
        val audio = arrayOf(
            FloatArray(CHUNK) { (0.15 * sin(2 * PI * 440.0 * it / 48_000.0)).toFloat() },
            FloatArray(CHUNK) { (0.15 * sin(2 * PI * 660.0 * it / 48_000.0)).toFloat() },
        )
        val scratchL = FloatArray(CHUNK)
        val scratchR = FloatArray(CHUNK)
        val work = arrayOf(scratchL, scratchR)

        try {
            repeat(WARMUP_ITERS) {
                for (g in 0 until guilds) {
                    audio[0].copyInto(scratchL)
                    audio[1].copyInto(scratchR)
                    stages[g].process(work, 0, CHUNK, null)
                }
            }

            val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
            val tid = Thread.currentThread().id
            val allocSupported = bean?.isThreadAllocatedMemorySupported == true && bean.isThreadAllocatedMemoryEnabled

            val times = LongArray(MEASURE_ITERS)
            val allocBefore = if (allocSupported) bean!!.getThreadAllocatedBytes(tid) else 0L
            for (it in 0 until MEASURE_ITERS) {
                val t0 = System.nanoTime()
                for (g in 0 until guilds) {
                    audio[0].copyInto(scratchL)
                    audio[1].copyInto(scratchR)
                    stages[g].process(work, 0, CHUNK, null)
                }
                times[it] = System.nanoTime() - t0
            }
            val allocAfter = if (allocSupported) bean!!.getThreadAllocatedBytes(tid) else 0L
            times.sort()
            val p50 = times[MEASURE_ITERS / 2]
            val p99 = times[(MEASURE_ITERS * 99) / 100]
            val allocPerChunk = if (allocSupported) (allocAfter - allocBefore) / MEASURE_ITERS / guilds else -1L
            return Result(label, p50, p99, allocPerChunk)
        } finally {
            stages.forEach { it.close() }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val loaded = MixerNativeLoader.ensureLoaded(true)
        println("mixer_native loaded=$loaded info=${MixerNativeLoader.infoSnapshot(true)}")
        val hrirSet = makeHeSuVi48Partitions()
        println("HRIR partitions=${hrirSet.partitions} speakers=${hrirSet.speakers}")

        for (guilds in listOf(1, 10, 50, 100)) {
            println("=== $guilds guild(s) (budget: 20,000,000 ns / chunk @ 50 chunks/s) ===")
            val runs = listOf(
                bench("Kotlin FocusStage(tone=true)", guilds) {
                    SpatialProcessor(true, 0.7f, FocusPreset.FOCUS, true, nativeEnabled = false, nativeSpatialEnabled = false)
                },
                bench("Native FocusStage(tone=true)", guilds) {
                    SpatialProcessor(true, 0.7f, FocusPreset.FOCUS, true, nativeEnabled = true, nativeSpatialEnabled = true)
                },
                bench("Kotlin HrirStage(5ch,${hrirSet.partitions}p)", guilds) {
                    SpatialProcessor(true, 0.7f, hrirSet, true, nativeEnabled = false, nativeSpatialEnabled = false)
                },
                bench("Native HrirStage(5ch,${hrirSet.partitions}p)", guilds) {
                    SpatialProcessor(true, 0.7f, hrirSet, true, nativeEnabled = true, nativeSpatialEnabled = true)
                },
            )
            for (r in runs) {
                val cpuPct = r.p50Ns.toDouble() / 20_000_000.0 * 100.0
                val coreEquiv = (r.p50Ns.toDouble() * CHUNKS_PER_SEC) / 1_000_000_000.0
                println(
                    String.format(
                        "%-34s p50=%9d ns (%6.2f%% of 20ms, %.3f cores)  p99=%9d ns  alloc=%d B/chunk",
                        r.label,
                        r.p50Ns,
                        cpuPct,
                        coreEquiv,
                        r.p99Ns,
                        r.allocBytesPerChunk,
                    ),
                )
            }
        }
    }
}
