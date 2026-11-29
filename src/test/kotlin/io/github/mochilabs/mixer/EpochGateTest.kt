package io.github.mochilabs.mixer

import kotlin.test.Test
import kotlin.test.assertTrue

class EpochGateTest {
    @Test
    fun `reset grace is capped so a huge value neither locks out nor overflows`() {
        val gate = EpochGate(1L)
        val before = System.currentTimeMillis()
        gate.recordReset(1L, "reset-huge-grace", Long.MAX_VALUE)
        val openAt = gate.windowOpenAt
        assertTrue(openAt > before, "the grace window overflowed instead of opening ($openAt)")
        assertTrue(
            openAt <= System.currentTimeMillis() + EpochGate.MAX_WINDOW_OPEN_GRACE_MS,
            "the grace window exceeds the ${EpochGate.MAX_WINDOW_OPEN_GRACE_MS} ms cap",
        )
    }
}
