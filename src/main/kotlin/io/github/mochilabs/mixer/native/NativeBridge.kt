package io.github.mochilabs.mixer

import java.nio.ByteBuffer

/**
 * Common JNI entrypoints implemented by `mixer-native` (`src/lib.rs`).
 *
 * Domain-specific DSP entrypoints live in dedicated bridge objects (`NativeSpatialBridge`,
 * `NativeAnalysisBridge`, `NativeTimescaleBridge`) gated by [buildFeatures] bits so partial
 * Cargo feature builds never trip `UnsatisfiedLinkError`.
 */
internal object NativeBridge {
    /** Must match `ABI_VERSION` in `mixer-native/src/lib.rs`. */
    const val ABI_VERSION: Int = 2

    const val FEATURE_SPATIAL: Int = 1 shl 0
    const val FEATURE_ANALYSIS: Int = 1 shl 1
    const val FEATURE_TIMESCALE: Int = 1 shl 2

    @JvmStatic
    external fun nativeAbiVersion(): Int

    @JvmStatic
    external fun nativeBuildFeatures(): Int

    @JvmStatic
    external fun nativeLastError(): Int

    /** SIMD kernels this CPU selects: 0 = scalar, 1 = AVX2+FMA, 2 = NEON. */
    @JvmStatic
    external fun nativeSimdLevel(): Int

    /** Message of the last panic caught on the calling thread, or null. Reading it clears it. */
    @JvmStatic
    external fun nativeTakeLastPanic(): String?

    // Test-only probes compiled only when Cargo feature `test-hooks` is enabled.
    // Must not be marked `internal` (Kotlin mangles internal names with `$<module>`, breaking JNI lookup).
    @JvmStatic
    external fun nativeTestCreate(gain: Float): Long

    @JvmStatic
    external fun nativeTestProcess(handle: Long, buf: ByteBuffer, offsetFloats: Int, lenFloats: Int): Int

    @JvmStatic
    external fun nativeTestDestroy(handle: Long): Int

    @JvmStatic
    external fun nativeTestPanic(): Int
}
