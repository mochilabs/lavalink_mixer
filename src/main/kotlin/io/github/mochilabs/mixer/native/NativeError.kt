package io.github.mochilabs.mixer

/**
 * Error codes returned across the JNI boundary. Matches `NativeError` in `mixer-native/src/ffi.rs`.
 */
enum class NativeError(val code: Int) {
    OK(0),
    NULL_POINTER(-1),
    INVALID_HANDLE(-2),
    INVALID_ARG(-3),
    BUFFER_TOO_SMALL(-4),
    MISALIGNED(-5),
    UNSUPPORTED_SAMPLE_RATE(-6),
    PANIC(-100),
    ABI_MISMATCH(-101),
    INTERNAL(-199);

    companion object {
        fun fromCode(code: Int): NativeError = entries.firstOrNull { it.code == code } ?: INTERNAL
    }
}
