package dev.n2k02.networkcore

import org.junit.Assert.*
import org.junit.Test

class LiveRecoveryPolicyTest {
    @Test fun bufferStepsAndDecay() {
        assertEquals(0L, LiveRecoveryPolicy.bufferFallback(0.0, 0, true).bufferMs)
        assertEquals(6_000L, LiveRecoveryPolicy.bufferFallback(1.0, 0, true).bufferMs)
        assertEquals(10_000L, LiveRecoveryPolicy.bufferFallback(3.0, 0, true).bufferMs)
        assertEquals(0L, LiveRecoveryPolicy.bufferFallback(4.0, 1_800_000, false).bufferMs)
    }
    @Test fun nextCheckJustCrossesThreshold() {
        for (i in 0..320) {
            val d = LiveRecoveryPolicy.bufferFallback(i / 10.0, 0, false)
            val t = d.nextCheckMs
            if (t == null) assertEquals(0L, d.bufferMs) else {
                assertEquals(d.bufferMs, LiveRecoveryPolicy.bufferFallback(d.score, t - 1, false).bufferMs)
                assertTrue(LiveRecoveryPolicy.bufferFallback(d.score, t, false).bufferMs < d.bufferMs)
            }
        }
    }
    @Test fun malformedAndExtreme() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0).forEach {
            assertEquals(0.0, LiveRecoveryPolicy.bufferFallback(it, 0, false).score, 0.0)
        }
        assertEquals(32.0, LiveRecoveryPolicy.bufferFallback(Double.MAX_VALUE, 0, true).score, 0.0)
        assertEquals(0.0, LiveRecoveryPolicy.bufferFallback(4.0, Long.MAX_VALUE, false).score, 0.0)
    }
    @Test fun boundedDelays() {
        val expected = listOf(5_000L,10_000L,20_000L,40_000L,60_000L,120_000L,120_000L)
        expected.forEachIndexed { n, delay ->
            assertEquals(LiveRecoveryDecision(delay, 15_000, 1_500, LivePolicyBackend.KOTLIN_FALLBACK),
                LiveRecoveryPolicy.recoveryFallback(n,false))
            assertEquals(LiveRecoveryDecision(delay.coerceAtLeast(10_000), 30_000,2_500,LivePolicyBackend.KOTLIN_FALLBACK),
                LiveRecoveryPolicy.recoveryFallback(n,true))
        }
        assertEquals(120_000L, LiveRecoveryPolicy.recoveryFallback(Int.MAX_VALUE,true).retryMs)
    }
    @Test fun missingNativeStillProducesSamePolicy() {
        val result = LiveRecoveryPolicy.buffer(2.0, 0, false)
        assertEquals(6000L, result.bufferMs)
        assertEquals(2.0, result.score, 0.0)
        assertTrue(requireNotNull(result.nextCheckMs) > 0)
    }
}
