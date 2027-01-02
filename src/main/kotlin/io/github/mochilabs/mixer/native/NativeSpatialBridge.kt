package io.github.mochilabs.mixer

import java.nio.ByteBuffer

/**
 * JNI entrypoints for Phase 1 Spatial DSP implemented in `mixer-native` (`src/spatial/mod.rs`).
 *
 * Methods are regular `@JvmStatic external` (never `internal`, which Kotlin mangles with
 * `$<module>` and breaks JNI symbol lookup). Callers must check
 * [MixerNativeLoader.isSpatialAvailable] before invoking any method here.
 */
internal object NativeSpatialBridge {
    /** [nativeSpatialProcess] flag: NaN or infinite input samples were replaced with silence. */
    const val REPAIRED_INPUT = 1

    /** [nativeSpatialProcess] flag: the stage rendered non-finite audio and was reset. */
    const val REPAIRED_STATE = 2

    @JvmStatic
    external fun nativeCreateHrirData(
        responsesFlat: FloatArray,
        lengths: IntArray,
        speakers: Int,
        gain: Float,
    ): Long

    @JvmStatic
    external fun nativeDestroyHrirData(ptr: Long): Int

    @JvmStatic
    external fun nativeCreateFocusStage(
        presetOrdinal: Int,
        tone: Boolean,
        makeup: Float,
        sidesHrirPtr: Long,
    ): Long

    @JvmStatic
    external fun nativeCreateHrirStage(hrirDataPtr: Long): Long

    /** Returns a negative [NativeError] code, or a combination of the `REPAIRED_*` flags (0: nothing to report). */
    @JvmStatic
    external fun nativeSpatialProcess(
        handle: Long,
        buf: ByteBuffer,
        samples: Int,
        from: Float,
        to: Float,
    ): Int

    @JvmStatic
    external fun nativeSpatialReset(handle: Long): Int

    @JvmStatic
    external fun nativeDestroySpatialStage(handle: Long): Int
}
