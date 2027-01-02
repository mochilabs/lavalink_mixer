package io.github.mochilabs.mixer

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Opt-in benchmark comparing Kotlin vs Rust native Phase 2 offline analysis. */
object AnalysisBenchmark {
    @JvmStatic
    fun main(args: Array<String>) {
        check(MixerNativeLoader.isAnalysisAvailable(true, true)) {
            "mixer_native analysis feature is not loaded; run with -PbuildNative=true"
        }
        val sr = 48_000
        val seconds = 30
        val frames30s = syntheticMusic(sr, seconds)
        val chunk10m = Array(2) { FloatArray(1920) { (0.3 * sin(2 * PI * 440 * it / sr)).toFloat() } }

        bench("BPM 30s stereo (unified)", warmup = 3, iters = 10,
            kotlin = { BpmDetector.analyzeUnified(frames30s, sr, allowNative = false) },
            native = { BpmDetector.analyzeUnified(frames30s, sr, allowNative = true) },
        )
        bench("Key 30s stereo", warmup = 3, iters = 10,
            kotlin = { KeyDetector.analyze(frames30s, sr * 30, allowNative = false) },
            native = { KeyDetector.analyze(frames30s, sr * 30, allowNative = true) },
        )
        val grid = ExtendedBeatGrid(124f, 0L, 0.9f)
        bench("Features 30s stereo", warmup = 3, iters = 10,
            kotlin = { TransitionFeatureAnalyzer.analyze(frames30s, 0L, grid, allowNative = false) },
            native = { TransitionFeatureAnalyzer.analyze(frames30s, 0L, grid, allowNative = true) },
        )
        val totalChunks10m = (600 * sr) / 1920
        bench("LoudnessMeter 10min stereo stream", warmup = 1, iters = 3,
            kotlin = {
                LoudnessMeter(sr, allowNative = false).use { m ->
                    repeat(totalChunks10m) { m.feed(chunk10m, 0, 1920) }
                    m.finish()
                }
            },
            native = {
                LoudnessMeter(sr, allowNative = true).use { m ->
                    repeat(totalChunks10m) { m.feed(chunk10m, 0, 1920) }
                    m.finish()
                }
            },
        )
    }

    private fun bench(name: String, warmup: Int, iters: Int, kotlin: () -> Any?, native: () -> Any?) {
        repeat(warmup) { kotlin() }
        repeat(warmup) { native() }
        val ktTimes = DoubleArray(iters) { measureMs(kotlin) }.sorted()
        val rsTimes = DoubleArray(iters) { measureMs(native) }.sorted()
        val ktP50 = ktTimes[iters / 2]
        val rsP50 = rsTimes[iters / 2]
        val speedup = ktP50 / rsP50
        println(String.format("%-36s Kotlin p50=%7.2f ms | Native p50=%7.2f ms | speedup=%.2fx", name, ktP50, rsP50, speedup))
    }

    private fun measureMs(block: () -> Any?): Double {
        val t0 = System.nanoTime()
        block()
        return (System.nanoTime() - t0) / 1e6
    }

    private fun syntheticMusic(sr: Int, seconds: Int): List<Array<FloatArray>> {
        val n = sr * seconds
        val l = FloatArray(n)
        val r = FloatArray(n)
        val rand = Random(42)
        val period = sr * 60.0 / 124.0
        var beat = 0
        while (beat * period < n - sr / 2) {
            val at = (beat * period).toInt()
            for (k in 0 until (0.1 * sr).toInt()) {
                val i = at + k
                if (i >= n) break
                val s = exp(-k / (0.03 * sr)).toFloat() * sin(2 * PI * 65 * k / sr).toFloat()
                l[i] += 0.7f * s
                r[i] += 0.7f * s
            }
            val off = at + (period / 2).toInt()
            for (k in 0 until (0.02 * sr).toInt()) {
                val i = off + k
                if (i >= n) break
                val h = 0.25f * exp(-k / (0.005 * sr)).toFloat() * (rand.nextFloat() * 2f - 1f)
                l[i] += h
                r[i] += h
            }
            beat++
        }
        for (i in 0 until n) {
            val chord = (0.12 * sin(2 * PI * 261.63 * i / sr) + 0.08 * sin(2 * PI * 329.63 * i / sr) + 0.06 * sin(2 * PI * 392.0 * i / sr)).toFloat()
            l[i] += chord
            r[i] += chord
        }
        return (0 until n step 1920).map { start ->
            val end = minOf(n, start + 1920)
            arrayOf(l.copyOfRange(start, end), r.copyOfRange(start, end))
        }
    }
}
