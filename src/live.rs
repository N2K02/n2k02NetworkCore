//! Bounded recovery decisions for a single OS-default-network live stream.
//! No transport acquisition, I/O, clock, or persistent handles live here.
pub const HALF_LIFE_MS: u64 = 600_000;
pub const MAX_AGE_MS: u64 = 86_400_000;
const MAX_SCORE: f64 = 32.0;

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct BufferDecision {
    pub score: f64,
    pub buffer_ms: u64,
    /// First millisecond to re-evaluate, relative to this score. None = no deadline.
    pub next_check_ms: Option<u64>,
}

fn sanitize(score: f64) -> f64 {
    if score.is_finite() { score.clamp(0.0, MAX_SCORE) } else { 0.0 }
}

fn decay(score: f64, elapsed_ms: u64) -> f64 {
    if elapsed_ms >= MAX_AGE_MS { return 0.0; }
    sanitize(score) * 0.5_f64.powf(elapsed_ms as f64 / HALF_LIFE_MS as f64)
}

fn required(score: f64) -> u64 {
    if score < 1.5 { 0 } else if score < 3.5 { 6_000 } else { 10_000 }
}

/// Re-evaluates score; interruption increments it. Binary search a bounded
/// monotone decay once at an event, not on every media load-control callback.
pub fn buffer(score: f64, elapsed_ms: u64, interrupted: bool) -> BufferDecision {
    let score = (decay(score, elapsed_ms) + if interrupted { 1.0 } else { 0.0 }).min(MAX_SCORE);
    let buffer_ms = required(score);
    let next_check_ms = if buffer_ms == 0 { None } else {
        let mut lo = 1;
        // Even the maximum score (32) falls to 1 after five half-lives,
        // below both buffer thresholds. Keep the exact binary-search
        // predicate and first-millisecond semantics with a tighter bound.
        let mut hi = 5 * HALF_LIFE_MS;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            if required(decay(score, mid)) < buffer_ms { hi = mid; } else { lo = mid + 1; }
        }
        Some(lo)
    };
    BufferDecision { score, buffer_ms, next_check_ms }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RecoveryDecision {
    pub retry_ms: u64,
    pub watchdog_ms: u64,
    pub settle_ms: u64,
}

/// Delay policy for media that the user already requested. Constrained mode
/// only slows reconnect attempts; it never changes the route or stops playback.
pub fn recovery(round: u32, constrained: bool) -> RecoveryDecision {
    const BACKOFF: [u64; 6] = [5_000, 10_000, 20_000, 40_000, 60_000, 120_000];
    let retry_ms = BACKOFF[(round.min(5)) as usize];
    RecoveryDecision {
        retry_ms: if constrained { retry_ms.max(10_000) } else { retry_ms },
        watchdog_ms: if constrained { 30_000 } else { 15_000 },
        settle_ms: if constrained { 2_500 } else { 1_500 },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tighter_search_matches_previous_deadline() {
        fn previous(score: f64, elapsed_ms: u64, interrupted: bool) -> BufferDecision {
            let score = (decay(score, elapsed_ms) + if interrupted { 1.0 } else { 0.0 }).min(MAX_SCORE);
            let buffer_ms = required(score);
            let next_check_ms = if buffer_ms == 0 { None } else {
                let mut lo = 1;
                let mut hi = MAX_AGE_MS;
                while lo < hi {
                    let mid = lo + (hi - lo) / 2;
                    if required(decay(score, mid)) < buffer_ms { hi = mid; } else { lo = mid + 1; }
                }
                Some(lo)
            };
            BufferDecision { score, buffer_ms, next_check_ms }
        }
        for i in 0..=3200 {
            for age in [0, 1, HALF_LIFE_MS, 5 * HALF_LIFE_MS, MAX_AGE_MS, u64::MAX] {
                for interrupted in [false, true] {
                    let score = f64::from(i) / 100.0;
                    assert_eq!(buffer(score, age, interrupted), previous(score, age, interrupted));
                }
            }
        }
        for threshold in [1.5f64, 3.5, 32.0] {
            for bits in [threshold.to_bits() - 1, threshold.to_bits(), threshold.to_bits() + 1] {
                let score = f64::from_bits(bits);
                assert_eq!(buffer(score, 0, false), previous(score, 0, false));
            }
        }
        for score in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY, -1.0, f64::MAX] {
            assert_eq!(buffer(score, 0, true), previous(score, 0, true));
        }
    }
    #[test]
    fn existing_radio_steps_and_decay() {
        assert_eq!(buffer(0.0, 0, false).buffer_ms, 0);
        let one = buffer(0.0, 0, true);
        assert_eq!(one.buffer_ms, 0);
        let two = buffer(one.score, 0, true);
        assert_eq!(two.buffer_ms, 6_000);
        let four = buffer(3.0, 0, true);
        assert_eq!(four.buffer_ms, 10_000);
        assert_eq!(buffer(four.score, 30 * 60_000, false).buffer_ms, 0);
        assert_eq!(buffer(4.0, MAX_AGE_MS, true).score, 1.0);
    }
    #[test]
    fn deadlines_never_cross_early() {
        for i in 0..=320 {
            let d = buffer(i as f64 / 10.0, 0, false);
            match d.next_check_ms {
                None => assert_eq!(d.buffer_ms, 0),
                Some(t) => {
                    assert!((1..=MAX_AGE_MS).contains(&t));
                    assert_eq!(buffer(d.score, t - 1, false).buffer_ms, d.buffer_ms);
                    assert!(buffer(d.score, t, false).buffer_ms < d.buffer_ms);
                }
            }
        }
    }
    #[test]
    fn malformed_and_saturated_inputs() {
        for f in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY, -1.0] {
            assert_eq!(buffer(f, 0, false).score, 0.0);
        }
        assert_eq!(buffer(f64::MAX, 0, true).score, 32.0);
        assert_eq!(buffer(4.0, u64::MAX, false).score, 0.0);
    }
    #[test]
    fn reconnect_is_bounded_without_radio_acquisition() {
        let expected = [5_000, 10_000, 20_000, 40_000, 60_000, 120_000, 120_000];
        for (i, delay) in expected.iter().enumerate() {
            assert_eq!(recovery(i as u32, false), RecoveryDecision {
                retry_ms: *delay, watchdog_ms: 15_000, settle_ms: 1_500,
            });
            assert_eq!(recovery(i as u32, true), RecoveryDecision {
                retry_ms: (*delay).max(10_000), watchdog_ms: 30_000, settle_ms: 2_500,
            });
        }
        assert_eq!(recovery(u32::MAX, true).retry_ms, 120_000);
    }
}
