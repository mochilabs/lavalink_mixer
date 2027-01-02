package io.github.mochilabs.mixer

import java.nio.ByteBuffer

/**
 * JNI entrypoints for Phase 3 Timescale (multichannel SIMD WSOLA) implemented in
 * `mixer-native` (`src/timescale/mod.rs`).
 *
 * Methods are regular `@JvmStatic external` (never `internal`, which Kotlin mangles with
 * `$<module>` and breaks JNI symbol lookup). Callers must check
 * [MixerNativeLoader.isTimescaleAvailable] before invoking any method here.
 */
internal object NativeTimescaleBridge {
    @JvmStatic
    external fun nativeCreate(channels: Int, sampleRate: Int): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long): Int

    @JvmStatic
    external fun nativeSetSpeed(handle: Long, speed: Double): Int

    @JvmStatic
    external fun nativeReset(handle: Long): Int

    @JvmStatic
    external fun nativeProcess(
        handle: Long,
        inBuf: ByteBuffer,
        inFrames: Int,
        inStrideFrames: Int,
        outBuf: ByteBuffer,
        outCapFrames: Int,
        metaBuf: ByteBuffer,
    ): Int

    @JvmStatic
    external fun nativeDrain(
        handle: Long,
        outBuf: ByteBuffer,
        outCapFrames: Int,
        metaBuf: ByteBuffer,
    ): Int

    @JvmStatic
    external fun nativeFlush(
        handle: Long,
        outBuf: ByteBuffer,
        outCapFrames: Int,
        metaBuf: ByteBuffer,
    ): Int
}
