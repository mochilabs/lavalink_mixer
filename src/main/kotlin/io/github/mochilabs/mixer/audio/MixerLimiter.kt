package io.github.mochilabs.mixer

import kotlin.math.abs

/** Knee start of the mix limiter; audio below this passes through bit-identically. */
internal const val SOFT_LIMIT_KNEE: Float = 0.9f

/**
 * Soft-knee limiter shared by the simple mix path and the automix chain: identity up to
 * [SOFT_LIMIT_KNEE], then a smooth, monotonic squeeze toward ±1 (see [MixerFilter] for why).
 */
internal fun softLimitSample(sample: Float): Float {
    val a = abs(sample)
    if (a <= SOFT_LIMIT_KNEE) return sample
    val x = (a - SOFT_LIMIT_KNEE) / (1f - SOFT_LIMIT_KNEE)
    val limited = SOFT_LIMIT_KNEE + (1f - SOFT_LIMIT_KNEE) * (x / (1f + x))
    return if (sample >= 0f) limited else -limited
}
