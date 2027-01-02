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

    /** Another thread is already inside a call on the same handle. */
    BUSY(-7),
    PANIC(-100),
    ABI_MISMATCH(-101),
    INTERNAL(-199);

    companion object {
        fun fromCode(code: Int): NativeError = entries.firstOrNull { it.code == code } ?: INTERNAL

        /**
         * Error name for logs, with the Rust panic message when there is one. Call it on the
         * thread that received [code].
         */
        fun describe(code: Int): String {
            val error = fromCode(code)
            if (error != PANIC) return error.name
            val message = runCatching { NativeBridge.nativeTakeLastPanic() }.getOrNull()
            return if (message == null) error.name else "${error.name}: $message"
        }
    }
}
