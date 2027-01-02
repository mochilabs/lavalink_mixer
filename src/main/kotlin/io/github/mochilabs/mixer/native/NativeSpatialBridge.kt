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
