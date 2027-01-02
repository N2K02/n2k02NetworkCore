//! Deterministic network selection from caller-provided *actual* transfer evidence.
//! Advisory only: this module acquires no networks, opens no sockets, uses no
//! persistent identifiers, and never authorizes a transfer or reserves a quota.
pub const STATE_LEN: usize = 27;
const MAX_KBPS: u64 = 100_000_000;
const MAX_HEADER_MS: u64 = 60_000;
const FRESH_MS: u64 = 60_000;
const DWELL_MS: u64 = 10_000;
const MIN_SAMPLE_BYTES: u64 = 64 * 1024;
const MIN_SAMPLE_MS: u64 = 10;
const MAX_SAMPLE_MS: u64 = 600_000;
const MAX_SAMPLE_BYTES: u64 = 512 * 1024 * 1024;

#[repr(i64)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum Route {
    #[default]
    Unavailable = 0,
    Default = 1,
    Wifi = 2,
    Mobile = 3,
    Dual = 4,
}
impl Route {
    pub fn from(v: i64) -> Option<Self> {
        Some(match v {
            0 => Self::Unavailable,
            1 => Self::Default,
            2 => Self::Wifi,
            3 => Self::Mobile,
            4 => Self::Dual,
            _ => return None,
        })
    }
    fn metric(self) -> Option<usize> {
        match self {
            Self::Default => Some(0),
            Self::Wifi => Some(1),
            Self::Mobile => Some(2),
            _ => None,
        }
    }
}
#[repr(i64)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum Mode {
    #[default]
    SystemDefault = 0,
    Auto = 1,
    WifiOnly = 2,
    MobileOnly = 3,
}
impl Mode {
    pub fn from(v: i64) -> Option<Self> {
        Some(match v {
            0 => Self::SystemDefault,
            1 => Self::Auto,
            2 => Self::WifiOnly,
            3 => Self::MobileOnly,
            _ => return None,
        })
    }
}
#[repr(i64)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Reason {
    NoRoute = 0,
    UserDefault = 1,
    UserWifi = 2,
    UserMobile = 3,
    Policy = 4,
    Quota = 5,
    Metered = 6,
    ColdStart = 7,
    WifiAdequate = 8,
    MeasuredBenefit = 9,
    Hysteresis = 10,
    Stale = 11,
    DefaultPreferred = 12,
    TransportFailures = 13,
}

/// Flags, explicit consent and positive quotas are caller-owned snapshots. Default route
/// means ordinary OS-selected transport, including trusted VPN/proxy; no process binding.
#[derive(Clone, Copy, Debug, Default)]
pub struct Policy {
    pub mode: Mode,
    pub default_validated: bool,
    pub default_metered: bool,
    pub wifi_validated: bool,
    pub wifi_metered: bool,
    pub mobile_validated: bool,
    pub mobile_roaming: bool,
    pub foreground: bool,
    pub explicit_routes: bool,
    pub mobile_consent: bool,
    pub dual_consent: bool,
    pub parallel_supported: bool,
    pub allow_metered: bool,
    pub vpn_or_proxy: bool,
    pub data_saver: bool,
    pub power_saver: bool,
    pub thermal_limited: bool,
    pub mobile_may_replace: bool,
    /// A host may request a secondary network only for an existing, explicit user
    /// action with positive quota. A warmup hint is NOT permission to open one.
    pub secondary_may_acquire: bool,
    pub remaining_mobile: u64,
    pub requested_bytes: u64,
    pub target_kbps: u64,
}
impl Policy {
    pub const FLAG_COUNT: u32 = 18;
    pub fn decode(
        mode: i64,
        flags: i64,
        remaining: i64,
        requested: i64,
        target: i64,
    ) -> Option<Self> {
        if flags < 0
            || (flags as u64) >> Self::FLAG_COUNT != 0
            || remaining < 0
            || requested < 0
            || target < 0
        {
            return None;
        }
        let b = |i: u32| flags & (1i64 << i) != 0;
        Some(Self {
            mode: Mode::from(mode)?,
            default_validated: b(0),
            default_metered: b(1),
            wifi_validated: b(2),
            wifi_metered: b(3),
            mobile_validated: b(4),
            mobile_roaming: b(5),
            foreground: b(6),
            explicit_routes: b(7),
            mobile_consent: b(8),
            dual_consent: b(9),
            parallel_supported: b(10),
            allow_metered: b(11),
            vpn_or_proxy: b(12),
            data_saver: b(13),
            power_saver: b(14),
            thermal_limited: b(15),
            mobile_may_replace: b(16),
            secondary_may_acquire: b(17),
            remaining_mobile: remaining as u64,
            requested_bytes: requested as u64,
            target_kbps: (target as u64).min(MAX_KBPS),
        })
    }
    fn explicit_ok(self) -> bool {
        self.foreground
            && self.explicit_routes
            && !self.vpn_or_proxy
            && !self.data_saver
            && !self.power_saver
            && !self.thermal_limited
    }
    fn default_ok(self) -> bool {
        self.default_validated && (!self.default_metered || self.allow_metered)
    }
    fn wifi_ok(self) -> bool {
        self.explicit_ok() && self.wifi_validated && (!self.wifi_metered || self.allow_metered)
    }
    fn quota_ok(self) -> bool {
        self.requested_bytes > 0 && self.remaining_mobile >= self.requested_bytes
    }
    fn mobile_base(self) -> bool {
        self.explicit_ok()
            && self.mobile_consent
            && self.allow_metered
            && !self.mobile_roaming
            && self.quota_ok()
    }
    fn mobile_ok(self) -> bool {
        self.mobile_base() && self.mobile_validated
    }
    fn dual_base(self) -> bool {
        self.wifi_ok() && self.mobile_base() && self.dual_consent && self.parallel_supported
    }
    fn dual_ok(self) -> bool {
        self.dual_base() && self.mobile_validated
    }
    fn eligible(self, r: Route) -> bool {
        match r {
            Route::Default => self.default_ok(),
            Route::Wifi => self.wifi_ok(),
            Route::Mobile => {
                self.mobile_ok() && (self.mode == Mode::MobileOnly || self.mobile_may_replace)
            }
            Route::Dual => self.dual_ok(),
            Route::Unavailable => false,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Outcome {
    Complete,
    TransportFailure,
    Ignored,
}
#[derive(Clone, Copy, Debug)]
pub struct Observation {
    pub route: Route,
    pub bytes: u64,
    pub elapsed_ms: u64,
    pub header_ms: u64,
    pub now_ms: u64,
    pub outcome: Outcome,
}
#[derive(Clone, Copy, Debug, Default)]
struct Metric {
    kbps: u64,
    header_ms: u64,
    error_permille: u64,
    samples: u64,
    last_ms: u64,
    last_success_ms: u64,
}
fn ewma(old: u64, new: u64) -> u64 {
    (old * 3 + new + 2) / 4
}
impl Metric {
    fn fresh(self, now: u64) -> bool {
        self.samples >= 2 && now >= self.last_success_ms && now - self.last_success_ms <= FRESH_MS
    }
    fn has_sample(self, now: u64) -> bool {
        self.samples > 0 && now >= self.last_success_ms && now - self.last_success_ms <= FRESH_MS
    }
    fn score(self, now: u64) -> u64 {
        if !self.fresh(now) {
            return 0;
        }
        let latency_penalty = 1_000
            + if self.header_ms == 0 {
                250
            } else {
                self.header_ms.min(5_000)
            };
        self.kbps * (1_000 - self.error_permille) / latency_penalty
    }
    fn update(&mut self, o: Observation) -> bool {
        if o.now_ms < self.last_ms || o.outcome == Outcome::Ignored || o.header_ms > MAX_HEADER_MS {
            return false;
        }
        if o.outcome == Outcome::TransportFailure {
            if self.samples == 0 {
                self.error_permille = 750
            } else {
                self.error_permille = ewma(self.error_permille, 1000)
            }
            self.last_ms = o.now_ms;
            return true;
        }
        if !(MIN_SAMPLE_BYTES..=MAX_SAMPLE_BYTES).contains(&o.bytes)
            || !(MIN_SAMPLE_MS..=MAX_SAMPLE_MS).contains(&o.elapsed_ms)
        {
            return false;
        }
        let measured = (o.bytes * 8 / o.elapsed_ms).clamp(1, MAX_KBPS);
        if !self.has_sample(o.now_ms) {
            self.kbps = measured;
            self.header_ms = o.header_ms;
            self.samples = 1;
            self.error_permille = ewma(self.error_permille, 0)
        } else {
            // React faster to collapsing goodput than to recovery, avoiding
            // repeated allocation to a congested link.
            self.kbps = if measured < self.kbps / 2 {
                (self.kbps + measured) / 2
            } else {
                ewma(self.kbps, measured)
            };
            if o.header_ms > 0 {
                self.header_ms = if self.header_ms == 0 {
                    o.header_ms
                } else {
                    ewma(self.header_ms, o.header_ms)
                };
            }
            self.samples = (self.samples + 1).min(8);
            self.error_permille = ewma(self.error_permille, 0);
        }
        self.last_ms = o.now_ms;
        self.last_success_ms = o.now_ms;
        true
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Decision {
    pub route: Route,
    pub reason: Reason,
    pub mobile_share_permille: u16,
    /// At most one already-requested, bounded segment may sample a secondary route
    /// when consent, validation and durable reservation are rechecked by host.
    pub warm_secondary: bool,
}
#[derive(Clone, Copy, Debug, Default)]
pub struct Selector {
    metrics: [Metric; 3],
    current: Route,
    challenger: Route,
    votes: u64,
    changed_ms: u64,
    last_decide_ms: u64,
    revision: u64,
    voted_revision: u64,
}
impl Selector {
    pub fn observe(&mut self, o: Observation) -> bool {
        let Some(i) = o.route.metric() else {
            return false;
        };
        if !self.metrics[i].update(o) {
            return false;
        }
        self.revision = self.revision.saturating_add(1);
        true
    }
    fn metric(&self, r: Route) -> Metric {
        r.metric().map_or(Metric::default(), |i| self.metrics[i])
    }
    fn decision(&self, p: Policy, now: u64) -> (Route, Reason, bool) {
        let fallback = if p.default_ok() {
            Route::Default
        } else {
            Route::Unavailable
        };
        match p.mode {
            Mode::SystemDefault => {
                return (
                    fallback,
                    if fallback == Route::Default {
                        Reason::UserDefault
                    } else {
                        Reason::NoRoute
                    },
                    false,
                )
            }
            Mode::WifiOnly => {
                return (
                    if p.wifi_ok() {
                        Route::Wifi
                    } else {
                        Route::Unavailable
                    },
                    if p.wifi_ok() {
                        Reason::UserWifi
                    } else if !p.explicit_ok() {
                        Reason::Policy
                    } else if p.wifi_metered && !p.allow_metered {
                        Reason::Metered
                    } else {
                        Reason::NoRoute
                    },
                    false,
                )
            }
            Mode::MobileOnly => {
                return (
                    if p.mobile_ok() {
                        Route::Mobile
                    } else {
                        Route::Unavailable
                    },
                    if p.mobile_ok() {
                        Reason::UserMobile
                    } else if !p.explicit_ok() || !p.mobile_consent || p.mobile_roaming {
                        Reason::Policy
                    } else if !p.quota_ok() {
                        Reason::Quota
                    } else if !p.allow_metered {
                        Reason::Metered
                    } else {
                        Reason::NoRoute
                    },
                    false,
                )
            }
            Mode::Auto => {}
        }
        if !p.explicit_ok() {
            return (fallback, Reason::Policy, false);
        }
        let w = self.metric(Route::Wifi);
        let m = self.metric(Route::Mobile);
        let d = self.metric(Route::Default);
        let ws = w.score(now);
        let ms = m.score(now);
        let ds = d.score(now);
        if !p.wifi_ok() {
            // Never acquire an unmeasured secondary as sole auto route. A host can
            // explicitly select mobile-only if that is what the person requested.
            if p.mobile_ok()
                && p.mobile_may_replace
                && ms > 0
                && (fallback == Route::Unavailable || ds > 0 && ms > ds * 3 / 2)
            {
                return (Route::Mobile, Reason::MeasuredBenefit, false);
            }
            return (
                fallback,
                if fallback == Route::Default {
                    Reason::DefaultPreferred
                } else {
                    Reason::NoRoute
                },
                false,
            );
        }
        // Wi-Fi idle/fast enough: conserve cellular bytes even with opt-in.
        if w.fresh(now) && p.target_kbps > 0 && w.kbps >= p.target_kbps && w.error_permille < 250 {
            return (Route::Wifi, Reason::WifiAdequate, false);
        }
        let warm = p.dual_base()
            && (p.mobile_validated || p.secondary_may_acquire)
            && w.has_sample(now)
            // A strong first sample is enough to postpone optional cellular
            // exploration, but not enough to promote a learned route.
            && (p.target_kbps == 0 || w.kbps < p.target_kbps)
            && ((m.samples < 2 && m.error_permille < 500)
                || (p.mobile_validated
                    && m.last_ms > 0
                    && now.saturating_sub(m.last_ms) > FRESH_MS));
        if p.dual_ok()
            && ws > 0
            && ms > 0
            && m.error_permille < 375
            && w.error_permille < 500
            // Useful asymmetric links need not be half as fast as Wi-Fi.
            // Require substantial demand pressure and at least 30% relative
            // effective goodput; partial relief can help even below target.
            && ms * 10 >= ws * 3
            && (p.target_kbps == 0 || w.kbps * 10 <= p.target_kbps * 9)
        {
            return (Route::Dual, Reason::MeasuredBenefit, false);
        }
        if p.mobile_ok()
            && p.mobile_may_replace
            && ws > 0
            && ms > ws * 3 / 2
            && m.error_permille < 250
        {
            return (Route::Mobile, Reason::MeasuredBenefit, false);
        }
        if ds > 0 && ws > 0 && ds > ws * 5 / 4 && p.default_ok() {
            return (Route::Default, Reason::MeasuredBenefit, false);
        }
        (
            Route::Wifi,
            if m.error_permille >= 500 {
                Reason::TransportFailures
            } else if !w.fresh(now) || warm {
                Reason::ColdStart
            } else {
                Reason::Stale
            },
            warm,
        )
    }
    pub fn select(&mut self, p: Policy, now: u64) -> Decision {
        // Caller monotonic clock rollback invalidates all learned telemetry,
        // never stretches elapsed or allows a stale high-scoring route.
        if now < self.last_decide_ms {
            *self = Self::default();
        }
        self.last_decide_ms = now;
        let (candidate, reason, warm) = self.decision(p, now);
        let old = self.current;
        let explicit = p.mode != Mode::Auto;
        let old_learned = match old {
            Route::Mobile => self.metric(Route::Mobile).fresh(now),
            Route::Dual => {
                self.metric(Route::Wifi).fresh(now) && self.metric(Route::Mobile).fresh(now)
            }
            _ => true,
        };
        let safe_return = matches!(old, Route::Dual | Route::Mobile)
            && !matches!(candidate, Route::Dual | Route::Mobile)
            && matches!(
                reason,
                Reason::WifiAdequate | Reason::TransportFailures | Reason::Stale | Reason::Policy
            );
        let immediate = explicit
            || old == Route::Unavailable
            || !p.eligible(old)
            || !old_learned
            || safe_return
            || candidate == Route::Unavailable;
        if old == candidate || immediate {
            self.challenger = Route::Unavailable;
            self.votes = 0;
            if old != candidate {
                self.current = candidate;
                self.changed_ms = now;
            }
            return self.finish(reason, warm, now);
        }
        // A repeated choice call with unchanged evidence is not a new vote.
        if self.challenger != candidate {
            self.challenger = candidate;
            self.votes = 0;
        }
        if self.voted_revision != self.revision {
            self.votes = (self.votes + 1).min(3);
            self.voted_revision = self.revision;
        }
        if self.votes >= 2 && now.saturating_sub(self.changed_ms) >= DWELL_MS {
            self.current = candidate;
            self.changed_ms = now;
            self.votes = 0;
            self.challenger = Route::Unavailable;
            self.finish(reason, warm, now)
        } else {
            self.finish(Reason::Hysteresis, warm && self.current == Route::Wifi, now)
        }
    }
    fn finish(&self, reason: Reason, warm: bool, now: u64) -> Decision {
        let share = if self.current == Route::Dual {
            let w = self.metric(Route::Wifi).score(now);
            let m = self.metric(Route::Mobile).score(now);
            if w == 0 || m == 0 {
                0
            } else {
                (m * 1000 / (m + w)).clamp(100, 500) as u16
            }
        } else {
            0
        };
        Decision {
            route: self.current,
            reason,
            mobile_share_permille: share,
            warm_secondary: warm && self.current == Route::Wifi,
        }
    }
    /// Serialized fixed state is owned by a host-session object. No native handle or storage.
    pub fn encode(self) -> [i64; STATE_LEN] {
        let mut a = [0; STATE_LEN];
        for (i, m) in self.metrics.iter().enumerate() {
            let j = i * 6;
            a[j] = m.kbps as i64;
            a[j + 1] = m.header_ms as i64;
            a[j + 2] = m.error_permille as i64;
            a[j + 3] = m.samples as i64;
            a[j + 4] = m.last_ms.min(i64::MAX as u64) as i64;
            a[j + 5] = m.last_success_ms.min(i64::MAX as u64) as i64;
        }
        a[18] = self.current as i64;
        a[19] = self.challenger as i64;
        a[20] = self.votes as i64;
        a[21] = self.changed_ms.min(i64::MAX as u64) as i64;
        a[22] = self.last_decide_ms.min(i64::MAX as u64) as i64;
        a[23] = self.revision.min(i64::MAX as u64) as i64;
        a[24] = self.voted_revision.min(i64::MAX as u64) as i64;
        a
    }
    pub fn decode(a: [i64; STATE_LEN]) -> Option<Self> {
        if a.iter().any(|&v| v < 0)
            || a[25] != 0
            || a[26] != 0
            || a[20] > 3
            || a[21] > a[22]
            || a[24] > a[23]
        {
            return None;
        }
        let mut metrics = [Metric::default(); 3];
        for (i, m) in metrics.iter_mut().enumerate() {
            let j = i * 6;
            if a[j] as u64 > MAX_KBPS
                || a[j + 1] as u64 > MAX_HEADER_MS
                || a[j + 2] > 1000
                || a[j + 3] > 8
                || a[j + 5] > a[j + 4]
            {
                return None;
            }
            *m = Metric {
                kbps: a[j] as u64,
                header_ms: a[j + 1] as u64,
                error_permille: a[j + 2] as u64,
                samples: a[j + 3] as u64,
                last_ms: a[j + 4] as u64,
                last_success_ms: a[j + 5] as u64,
            };
        }
        Some(Self {
            metrics,
            current: Route::from(a[18])?,
            challenger: Route::from(a[19])?,
            votes: a[20] as u64,
            changed_ms: a[21] as u64,
            last_decide_ms: a[22] as u64,
            revision: a[23] as u64,
            voted_revision: a[24] as u64,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn opt() -> Policy {
        Policy {
            mode: Mode::Auto,
            default_validated: true,
            wifi_validated: true,
            mobile_validated: true,
            foreground: true,
            explicit_routes: true,
            mobile_consent: true,
            dual_consent: true,
            parallel_supported: true,
            allow_metered: true,
            remaining_mobile: 10_000_000,
            requested_bytes: 2_000_001,
            target_kbps: 20_000,
            ..Default::default()
        }
    }
    fn sample(s: &mut Selector, r: Route, kbps: u64, now: u64) {
        assert!(s.observe(Observation {
            route: r,
            bytes: kbps * 125,
            elapsed_ms: 1000,
            header_ms: 100,
            now_ms: now,
            outcome: Outcome::Complete
        }));
    }
    #[test]
    fn no_opt_in_and_policy_blocks_are_hard() {
        let mut s = Selector::default();
        assert_eq!(s.select(Policy::default(), 0).route, Route::Unavailable);
        for p in [
            Policy {
                mobile_consent: false,
                ..opt()
            },
            Policy {
                dual_consent: false,
                ..opt()
            },
            Policy {
                remaining_mobile: 0,
                ..opt()
            },
            Policy {
                vpn_or_proxy: true,
                ..opt()
            },
            Policy {
                mobile_roaming: true,
                ..opt()
            },
            Policy {
                data_saver: true,
                ..opt()
            },
            Policy {
                power_saver: true,
                ..opt()
            },
            Policy {
                thermal_limited: true,
                ..opt()
            },
        ] {
            let d = s.select(p, 1);
            assert_ne!(d.route, Route::Mobile);
            assert_ne!(d.route, Route::Dual);
            assert!(!d.warm_secondary);
        }
    }
    #[test]
    fn cold_start_and_wifi_adequacy() {
        let mut s = Selector::default();
        assert_eq!(s.select(opt(), 0).route, Route::Wifi);
        sample(&mut s, Route::Wifi, 40_000, 1000);
        sample(&mut s, Route::Wifi, 40_000, 2000);
        let d = s.select(opt(), 2000);
        assert_eq!(d.route, Route::Wifi);
        assert_eq!(d.reason, Reason::WifiAdequate);
        assert!(!d.warm_secondary);
    }
    #[test]
    fn strong_first_wifi_sample_suppresses_optional_warmup() {
        let mut s = Selector::default();
        let p = opt();
        s.select(p, 0);
        sample(&mut s, Route::Wifi, 40_000, 1000);
        assert!(!s.select(p, 1000).warm_secondary);
    }
    #[test]
    fn asymmetric_paths_can_offer_partial_relief() {
        let mut s = Selector::default();
        let p = Policy { target_kbps: 40_000, ..opt() };
        s.select(p, 0);
        sample(&mut s, Route::Wifi, 20_000, 1000);
        sample(&mut s, Route::Wifi, 20_000, 2000);
        sample(&mut s, Route::Mobile, 7_000, 3000);
        sample(&mut s, Route::Mobile, 7_000, 4000);
        s.select(p, 4000);
        sample(&mut s, Route::Wifi, 20_000, 11_001);
        let d=s.select(p, 11_001);
        assert_eq!(d.route, Route::Dual);
        assert!((250..=270).contains(&d.mobile_share_permille));
        let enough=Policy { target_kbps: 15_000, ..p };
        assert_eq!(s.select(enough, 11_002).route, Route::Wifi);
    }
    #[test]
    fn measured_dual_hysteresis_and_no_repeated_votes() {
        let mut s = Selector::default();
        let p = opt();
        s.select(p, 0);
        sample(&mut s, Route::Wifi, 12_000, 1000);
        assert!(s.select(p, 1000).warm_secondary);
        sample(&mut s, Route::Wifi, 12_000, 2000);
        sample(&mut s, Route::Mobile, 12_000, 3000);
        sample(&mut s, Route::Mobile, 12_000, 4000);
        assert_eq!(s.select(p, 4000).route, Route::Wifi);
        for now in 4001..11_000 {
            assert_eq!(s.select(p, now).route, Route::Wifi)
        }
        sample(&mut s, Route::Wifi, 12_000, 11_001);
        let d = s.select(p, 11_001);
        assert_eq!(d.route, Route::Dual);
        assert_eq!(d.mobile_share_permille, 500);
        let d = s.select(
            Policy {
                thermal_limited: true,
                ..p
            },
            11_002,
        );
        assert_eq!(d.route, Route::Default);
        assert_eq!(d.mobile_share_permille, 0);
    }
    #[test]
    fn underperforming_mobile_and_stale() {
        let mut s = Selector::default();
        let p = opt();
        s.select(p, 0);
        for i in 1..4 {
            sample(&mut s, Route::Wifi, 12_000, i * 1000);
            sample(&mut s, Route::Mobile, 2_000, i * 1000);
            assert_ne!(s.select(p, i * 1000).route, Route::Dual)
        }
        let d = s.select(p, 80_000);
        assert_eq!(d.route, Route::Wifi);
        assert!(!d.warm_secondary);
        sample(&mut s, Route::Wifi, 12_000, 80_001);
        assert!(s.select(p, 80_001).warm_secondary);
        let d = s.select(p, 10);
        assert_eq!(d.route, Route::Wifi);
        assert!(!d.warm_secondary);
    }
    #[test]
    fn strict_user_and_quota_override() {
        let mut s = Selector::default();
        let p = opt();
        assert_eq!(
            s.select(
                Policy {
                    mode: Mode::MobileOnly,
                    ..p
                },
                0
            )
            .route,
            Route::Mobile
        );
        assert_eq!(
            s.select(
                Policy {
                    mode: Mode::MobileOnly,
                    remaining_mobile: 0,
                    ..p
                },
                1
            )
            .route,
            Route::Unavailable
        );
        assert_eq!(
            s.select(
                Policy {
                    mode: Mode::WifiOnly,
                    wifi_metered: true,
                    allow_metered: false,
                    ..p
                },
                2
            )
            .route,
            Route::Unavailable
        );
        assert_eq!(
            s.select(
                Policy {
                    mode: Mode::WifiOnly,
                    ..p
                },
                3
            )
            .route,
            Route::Wifi
        );
        assert_eq!(
            s.select(
                Policy {
                    mode: Mode::WifiOnly,
                    vpn_or_proxy: true,
                    ..p
                },
                4
            )
            .route,
            Route::Unavailable
        );
    }
    #[test]
    fn bounded_invalid_state_and_ignored_failure() {
        let mut s = Selector::default();
        sample(&mut s, Route::Wifi, 10_000, 1000);
        let old = s.encode();
        assert!(!s.observe(Observation {
            route: Route::Wifi,
            bytes: 1,
            elapsed_ms: 1,
            header_ms: 1,
            now_ms: 1001,
            outcome: Outcome::Ignored
        }));
        assert_eq!(old, s.encode());
        let mut bad = old;
        bad[0] = i64::MAX;
        assert!(Selector::decode(bad).is_none());
        assert_eq!(Selector::decode(old).unwrap().encode(), old);
        assert!(Policy::decode(1, 1 << 40, 0, 0, 0).is_none());
    }
    #[test]
    fn alternating_jitter_does_not_promote_weak_path() {
        let mut s = Selector::default();
        let p = opt();
        s.select(p, 0);
        for i in 1..100 {
            sample(&mut s, Route::Wifi, 19_000 + (i % 2) * 2000, i * 1000);
            sample(&mut s, Route::Mobile, 2_000 + (i % 2) * 8000, i * 1000);
            assert_ne!(s.select(p, i * 1000).route, Route::Dual);
        }
    }
    #[test]
    fn failures_drop_route_and_stale_validated_can_relearn() {
        let mut s = Selector::default();
        let p = opt();
        s.select(p, 0);
        sample(&mut s, Route::Wifi, 12_000, 1000);
        sample(&mut s, Route::Wifi, 12_000, 2000);
        sample(&mut s, Route::Mobile, 12_000, 3000);
        sample(&mut s, Route::Mobile, 12_000, 4000);
        s.select(p, 4000);
        sample(&mut s, Route::Wifi, 12_000, 11_001);
        assert_eq!(s.select(p, 11_001).route, Route::Dual);
        for i in 0..4 {
            assert!(s.observe(Observation {
                route: Route::Mobile,
                bytes: 0,
                elapsed_ms: 1000,
                header_ms: 0,
                now_ms: 12_000 + i,
                outcome: Outcome::TransportFailure
            }));
        }
        assert_eq!(s.select(p, 12_004).route, Route::Wifi);
        sample(&mut s, Route::Wifi, 12_000, 80_000);
        assert!(s.select(p, 80_000).warm_secondary);
        assert!(
            !s.select(
                Policy {
                    mobile_validated: false,
                    secondary_may_acquire: false,
                    ..p
                },
                80_001
            )
            .warm_secondary
        );
    }
    #[test]
    fn stale_success_cannot_be_refreshed_by_failure() {
        let mut s = Selector::default();
        let p = opt();
        s.select(p, 0);
        sample(&mut s, Route::Wifi, 12_000, 1000);
        sample(&mut s, Route::Wifi, 12_000, 2000);
        sample(&mut s, Route::Mobile, 12_000, 3000);
        sample(&mut s, Route::Mobile, 12_000, 4000);
        s.select(p, 4000);
        sample(&mut s, Route::Wifi, 12_000, 11_001);
        assert_eq!(s.select(p, 11_001).route, Route::Dual);
        sample(&mut s, Route::Wifi, 12_000, 80_000);
        assert!(s.observe(Observation {
            route: Route::Mobile,
            bytes: 0,
            elapsed_ms: 1000,
            header_ms: 0,
            now_ms: 80_001,
            outcome: Outcome::TransportFailure
        }));
        assert!(!s.metric(Route::Mobile).fresh(80_001));
        assert_eq!(s.select(p, 80_001).route, Route::Wifi);
        sample(&mut s, Route::Mobile, 12_000, 81_000);
        assert!(!s.metric(Route::Mobile).fresh(81_000));
        sample(&mut s, Route::Mobile, 12_000, 82_000);
        assert!(s.metric(Route::Mobile).fresh(82_000));
    }
}


/// Verified-download share admission. The Android host owns the route lock,
/// actual durable reservation, network permissions and I/O. This function
/// cannot grant those permissions; it only accepts a bounded local share.
/// Returns 0 (Wi-Fi), 1 (regular mobile), or 2 (warm secondary).
pub fn update_share(scheduled: u64, reserved: u64, pending: u64, bytes: u64,
    remaining: u64, share: u32, warm_requested: bool, warm_in_flight: bool) -> u8 {
    if bytes == 0 || bytes > remaining || share > 500 { return 0; }
    let warm = warm_requested && !warm_in_flight;
    let cap = if warm { 500 } else { share };
    if cap == 0 { return 0; }
    // Widen before adding and multiplying, including the in-flight payload.
    let mobile = reserved as u128 + pending as u128 + bytes as u128;
    if mobile * 1000 > scheduled as u128 * cap as u128 { return 0; }
    if warm { 2 } else { 1 }
}

#[cfg(test)]
mod update_share_tests {
    use super::update_share;
    #[test]
    fn cap_includes_pending_and_reservations() {
        assert_eq!(update_share(200,0,0,100,100,500,false,false),1);
        assert_eq!(update_share(200,50,1,50,100,500,false,false),0);
        assert_eq!(update_share(200,50,0,50,100,500,false,false),1);
        assert_eq!(update_share(200,0,0,100,99,500,false,false),0);
        assert_eq!(update_share(200,0,0,1,100,501,false,false),0);
        assert_eq!(update_share(200,0,0,0,100,500,false,false),0);
    }
    #[test]
    fn warmup_cannot_exceed_half_or_duplicate() {
        assert_eq!(update_share(200,0,0,100,100,0,true,false),2);
        assert_eq!(update_share(199,0,0,100,100,0,true,false),0);
        assert_eq!(update_share(200,0,0,100,100,0,true,true),0);
        assert_eq!(update_share(200,0,0,100,100,500,true,true),1);
    }
    #[test]
    fn extreme_values_do_not_wrap_to_permission() {
        let n=u64::MAX;
        assert_eq!(update_share(n,n,n,1,n,500,false,false),0);
        assert_eq!(update_share(n,0,0,n/2,n,500,false,false),1);
        assert_eq!(update_share(n,0,0,n/2+1,n,500,false,false),0);
    }
}

#[cfg(test)]
mod congestion_regression {
    use super::*;
    #[test]
    fn sharp_goodput_drop_is_learned_quickly() {
        let mut metric = Metric::default();
        for (now_ms, bytes) in [(1000, 1_000_000), (2000, 1_000_000), (3000, 100_000)] {
            assert!(metric.update(Observation {
                route: Route::Wifi, bytes, elapsed_ms: 1000,
                header_ms: 20, now_ms, outcome: Outcome::Complete,
            }));
        }
        assert_eq!(metric.kbps, 4400);
        assert!(metric.fresh(3000));
    }
}
