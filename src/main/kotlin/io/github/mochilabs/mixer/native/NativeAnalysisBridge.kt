package io.github.mochilabs.mixer

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * JNI entrypoints for Phase 2 Offline Analysis implemented in `mixer-native` (`src/analysis/mod.rs`).
 *
 * Methods are regular `@JvmStatic external` (never `internal`, which Kotlin mangles with
 * `$<module>` and breaks JNI symbol lookup). Callers must check
 * [MixerNativeLoader.isAnalysisAvailable] before invoking any method here.
 */
internal object NativeAnalysisBridge {
    const val BPM_OUT_LEN = 8
    const val KEY_OUT_LEN = 5
    const val FEATURES_HEADER_LEN = 21
    const val FEATURES_CANDIDATES_LEN = 16

    @JvmStatic
    external fun nativeDetectBpm(
        pcm: ByteBuffer,
        channels: Int,
        frames: Int,
        sampleRate: Int,
        minBpm: Float,
        maxBpm: Float,
        out: DoubleArray,
    ): Int

    @JvmStatic
    external fun nativeDetectKey(
        pcm: ByteBuffer,
        channels: Int,
        frames: Int,
        maxSamples: Int,
        out: DoubleArray,
    ): Int

    @JvmStatic
    external fun nativeAnalyzeFeatures(
        pcm: ByteBuffer,
        channels: Int,
        frames: Int,
        windowStartMs: Long,
        hasGrid: Boolean,
        gridPeriodMs: Double,
        outHeader: DoubleArray,
        outCandidates: DoubleArray,
    ): Int

    @JvmStatic
    external fun nativeLoudnessCreate(sampleRate: Int): Long

    @JvmStatic
    external fun nativeLoudnessFeed(
        handle: Long,
        pcm: ByteBuffer,
        channels: Int,
        frames: Int,
    ): Int

    @JvmStatic
    external fun nativeLoudnessFinish(handle: Long, out: FloatArray): Int

    @JvmStatic
    external fun nativeLoudnessReset(handle: Long): Int

    @JvmStatic
    external fun nativeLoudnessDestroy(handle: Long): Int
}

/** Pre-packed planar `f32` PCM view backed by a bounded [DirectFloatBuffer]. */
internal class PackedPcm(
    val buffer: DirectFloatBuffer,
    val channels: Int,
    val frames: Int,
)

/**
 * Bounded pool of planar `DirectByteBuffer`s for Phase 2 batch analysis.
 *
 * Enforces the cross-review memory cap of 32s stereo at 48 kHz (`12.29 MB`) per
 * active worker and keeps at most [MAX_POOLED_BUFFERS] buffers retained JVM-wide.
 * Inputs exceeding [MAX_ANALYSIS_FLOATS] return `null` so callers fall back
 * transparently to Kotlin without truncating.
 */
internal object NativeAnalysisBuffers {
    const val MAX_ANALYSIS_FLOATS = 32 * 48_000 * 2 // 3,072,000 floats (~12.29 MB)
    private const val MAX_POOLED_BUFFERS = 2

    private val pool = ConcurrentLinkedQueue<DirectFloatBuffer>()
    private val poolSize = AtomicInteger(0)

    /**
     * Packs [frames] into planar `[ch0: totalFrames][ch1: totalFrames]...` order.
     * Returns `null` if empty or larger than [MAX_ANALYSIS_FLOATS].
     * Missing channels in ragged chunks are zero-filled.
     */
    fun <R> withPackedPcm(
        frames: List<Array<FloatArray>>,
        maxFrames: Int = Int.MAX_VALUE,
        requireUniformChannels: Boolean = false,
        block: (PackedPcm) -> R,
    ): R? {
        if (frames.isEmpty()) return null
        val channels = if (requireUniformChannels) {
            val c0 = frames[0].size
            if (c0 <= 0) return null
            if (frames.any { it.size != c0 }) return null
            c0
        } else {
            frames.maxOfOrNull { it.size } ?: return null
        }
        if (channels <= 0) return null

        var totalFrames = 0L
        for (f in frames) {
            val len = if (requireUniformChannels) {
                val m = f.minOfOrNull { it.size } ?: 0
                if (f.any { it.size != m }) return null
                m
            } else {
                f[0].size
            }
            totalFrames += len
            if (totalFrames >= maxFrames) {
                totalFrames = maxFrames.toLong()
                break
            }
        }
        if (totalFrames <= 0L) return null
        val neededLong = totalFrames * channels.toLong()
        if (neededLong > MAX_ANALYSIS_FLOATS.toLong()) {
            NativeLog.debug { "analysis window of $totalFrames samples x $channels ch exceeds the native buffer; using Kotlin" }
            return null
        }

        val frameCount = totalFrames.toInt()
        val neededFloats = neededLong.toInt()
        val buf = acquire(neededFloats)
        try {
            packInto(buf, frames, channels, frameCount)
            return block(PackedPcm(buf, channels, frameCount))
        } finally {
            release(buf)
        }
    }

    private fun packInto(
        buf: DirectFloatBuffer,
        frames: List<Array<FloatArray>>,
        channels: Int,
        frameCount: Int,
    ) {
        val floats = buf.floats
        floats.clear()
        for (c in 0 until channels) {
            floats.position(c * frameCount)
            var written = 0
            for (f in frames) {
                val len = minOf(f[0].size, frameCount - written)
                if (len <= 0) break
                if (c < f.size && f[c].size >= len) {
                    floats.put(f[c], 0, len)
                } else {
                    for (i in 0 until len) floats.put(0f)
                }
                written += len
                if (written >= frameCount) break
            }
        }
        floats.position(0)
        buf.bytes.clear()
    }

    private fun acquire(minFloats: Int): DirectFloatBuffer {
        var reusable: DirectFloatBuffer? = null
        while (true) {
            val candidate = pool.poll() ?: break
            poolSize.decrementAndGet()
            if (candidate.capacityFloats >= minFloats) {
                reusable = candidate
                break
            }
        }
        return reusable ?: DirectFloatBuffer(minFloats)
    }

    private fun release(buf: DirectFloatBuffer) {
        if (buf.capacityFloats > MAX_ANALYSIS_FLOATS) return
        while (true) {
            val cur = poolSize.get()
            if (cur >= MAX_POOLED_BUFFERS) return
            if (poolSize.compareAndSet(cur, cur + 1)) {
                pool.offer(buf)
                return
            }
        }
    }
}
