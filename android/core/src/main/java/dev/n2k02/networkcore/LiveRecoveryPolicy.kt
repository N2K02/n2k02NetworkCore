package dev.n2k02.networkcore

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

/** Identity only; never reports a network handle, URL or address. */
enum class LivePolicyBackend { RUST, KOTLIN_FALLBACK }

data class LiveBufferDecision(
    val score: Double, val bufferMs: Long, val nextCheckMs: Long?,
    val backend: LivePolicyBackend,
)
data class LiveRecoveryDecision(
    val retryMs: Long, val watchdogMs: Long, val settleMs: Long,
    val backend: LivePolicyBackend,
)

/**
 * Single-default-network live recovery policy. Calls are synchronous, bounded
 * and deterministic; the host owns timers, permission, playback and cancellation.
 * Native absence (including unsupported ABI) falls back without changing the route.
 */
object LiveRecoveryPolicy {
    private val nativeDisabled = AtomicBoolean(false)

    fun buffer(score: Double, elapsedMs: Long, interrupted: Boolean): LiveBufferDecision {
        if (!nativeDisabled.get() && RustCore.available) {
            try {
                val raw = RustCore.liveBufferNative(score, elapsedMs, interrupted)
                if (raw?.size == 3 && raw[0].isFinite() && raw[0] in 0.0..32.0 &&
                    (raw[1] == 0.0 || raw[1] == 6000.0 || raw[1] == 10000.0) &&
                    ((raw[1] == 0.0 && raw[2] == -1.0) ||
                     (raw[1] != 0.0 && raw[2] in 1.0..86_400_000.0 && raw[2] == raw[2].toLong().toDouble()))) {
                    return LiveBufferDecision(raw[0], raw[1].toLong(),
                        raw[2].takeIf { it >= 0.0 }?.toLong(), LivePolicyBackend.RUST)
                }
                nativeDisabled.set(true)
            } catch (_: LinkageError) {
                nativeDisabled.set(true)
            }
        }
        return bufferFallback(score, elapsedMs, interrupted)
    }

    fun recovery(round: Int, constrained: Boolean): LiveRecoveryDecision {
        if (!nativeDisabled.get() && RustCore.available) {
            try {
                val raw = RustCore.liveRecoveryNative(round, constrained)
                if (raw?.size == 3 && raw[0] in 5_000L..120_000L &&
                    raw[1] in 15_000L..30_000L && raw[2] in 1_500L..2_500L) {
                    return LiveRecoveryDecision(raw[0], raw[1], raw[2], LivePolicyBackend.RUST)
                }
                nativeDisabled.set(true)
            } catch (_: LinkageError) {
                nativeDisabled.set(true)
            }
        }
        return recoveryFallback(round, constrained)
    }

    private const val HALF_LIFE = 600_000.0
    private const val MAX_AGE = 86_400_000L
    private fun sanitize(score: Double) = if (score.isFinite()) score.coerceIn(0.0, 32.0) else 0.0
    private fun decay(score: Double, age: Long): Double =
        if (age >= MAX_AGE) 0.0 else sanitize(score) * 0.5.pow(age.coerceAtLeast(0L) / HALF_LIFE)
    private fun required(score: Double): Long = when {
        score < 1.5 -> 0L
        score < 3.5 -> 6_000L
        else -> 10_000L
    }

    internal fun bufferFallback(score: Double, elapsedMs: Long, interrupted: Boolean): LiveBufferDecision {
        val current = (decay(score, elapsedMs) + if (interrupted) 1.0 else 0.0).coerceAtMost(32.0)
        val requiredMs = required(current)
        val next = if (requiredMs == 0L) null else {
            var lo = 1L
            var hi = MAX_AGE
            while (lo < hi) {
                val mid = lo + (hi - lo) / 2
                if (required(decay(current, mid)) < requiredMs) hi = mid else lo = mid + 1
            }
            lo
        }
        return LiveBufferDecision(current, requiredMs, next, LivePolicyBackend.KOTLIN_FALLBACK)
    }

    private val backoff = longArrayOf(5_000, 10_000, 20_000, 40_000, 60_000, 120_000)
    internal fun recoveryFallback(round: Int, constrained: Boolean): LiveRecoveryDecision {
        val retry = backoff[round.coerceIn(0, backoff.lastIndex)]
        return LiveRecoveryDecision(if (constrained) retry.coerceAtLeast(10_000) else retry,
            if (constrained) 30_000 else 15_000,
            if (constrained) 2_500 else 1_500, LivePolicyBackend.KOTLIN_FALLBACK)
    }
}

