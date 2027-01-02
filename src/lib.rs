//! Transport-independent network policy and range planning primitives.
//! Android socket transport, JNI and persistent budgets are not implemented yet.
#![forbid(unsafe_code)]

pub mod transfer;
pub mod http;
pub mod body;
pub mod resume;
pub mod network;
pub mod storage;
pub mod parallel;

#[derive(Clone, Copy, Debug, Default)]
pub struct BoostPolicy {
    pub opted_in: bool,
    pub wifi_validated: bool,
    pub cellular_validated: bool,
    pub vpn_or_proxy: bool,
    pub roaming: bool,
    pub data_saver: bool,
    pub battery_saver: bool,
    pub thermal_limited: bool,
    pub wifi_only: bool,
    pub remaining_cellular_bytes: u64,
}
impl BoostPolicy {
    pub fn allowed(self) -> bool {
        self.opted_in && self.wifi_validated && self.cellular_validated
            && !self.vpn_or_proxy && !self.roaming && !self.data_saver
            && !self.battery_saver && !self.thermal_limited && !self.wifi_only
            && self.remaining_cellular_bytes > 0
    }
}
/// Half-open byte range, avoiding inclusive-end arithmetic overflow.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Span { pub start: u64, pub end: u64 }
/// At most 32 nonempty, disjoint ranges. A caller must independently verify
/// HTTP 206, resource identity and strong validators before parallel transfer.
pub fn plan_ranges(size: u64, requested: usize, min_chunk: u64) -> Vec<Span> {
    if size == 0 { return Vec::new(); }
    let count = (requested.clamp(1, 32) as u64)
        .min((size / min_chunk.max(1)).max(1));
    let base = size / count;
    let extra = size % count;
    let mut start = 0;
    (0..count).map(|i| {
        let end = start + base + u64::from(i < extra);
        let span = Span { start, end };
        start = end;
        span
    }).collect()
}
/// Suggested worker count; bounded and never increases pressure when playback
/// already has sufficient throughput or the device is resource-constrained.
pub fn workers(current: u8, max: u8, throughput: u64, target: u64,
               constrained: bool) -> u8 {
    let cap = max.clamp(1, 32);
    let current = current.clamp(1, cap);
    if constrained { return 1; }
    if target == 0 || throughput >= target.saturating_add(target / 2) {
        return current.saturating_sub(1).max(1);
    }
    if throughput < target { return current.saturating_add(1).min(cap); }
    current
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn default_denies() { assert!(!BoostPolicy::default().allowed()); }
    #[test] fn blockers_deny() {
        let p = BoostPolicy { opted_in: true, wifi_validated: true,
            cellular_validated: true, remaining_cellular_bytes: 1, ..Default::default() };
        assert!(p.allowed());
        for denied in [
            BoostPolicy { opted_in: false, ..p },
            BoostPolicy { wifi_validated: false, ..p },
            BoostPolicy { cellular_validated: false, ..p },
            BoostPolicy { vpn_or_proxy: true, ..p },
            BoostPolicy { roaming: true, ..p },
            BoostPolicy { data_saver: true, ..p },
            BoostPolicy { battery_saver: true, ..p },
            BoostPolicy { thermal_limited: true, ..p },
            BoostPolicy { wifi_only: true, ..p },
            BoostPolicy { remaining_cellular_bytes: 0, ..p },
        ] { assert!(!denied.allowed()); }
    }
    #[test] fn ranges_cover_exactly() {
        for size in [0, 1, 2, 33, 1024, u64::MAX] {
            for count in [0, 1, 4, 32, usize::MAX] {
                for minimum in [0, 1, 7, 1024, u64::MAX] {
                    let spans = plan_ranges(size, count, minimum);
                    assert!(spans.len() <= 32);
                    let mut pos = 0;
                    for s in spans { assert_eq!(s.start, pos); assert!(s.end > s.start); pos = s.end; }
                    assert_eq!(pos, size);
                }
            }
        }
    }
    #[test] fn adaptive_workers_bounded() {
        assert_eq!(workers(4, 8, 5, 10, false), 5);
        assert_eq!(workers(4, 8, 20, 10, false), 3);
        assert_eq!(workers(4, 8, 10, 10, false), 4);
        assert_eq!(workers(8, 8, 0, 10, false), 8);
        assert_eq!(workers(8, 8, 0, 10, true), 1);
        assert_eq!(workers(0, 0, 0, 10, false), 1);
    }
}

pub mod durable;

pub mod download;
pub mod live;

pub mod measurement;
pub mod measurement_transport;

pub mod passive;

pub mod adaptive;
