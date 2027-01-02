# n2k02NetworkCore

Shared modular Rust networking core for N2K02 Android apps. Experimental Android Maven artifacts are published after CI; the first stable version is not yet released. See [stable release requirements and promotion](STABLE_RELEASE.md).

Goals: adaptive parallel HTTP range transfers, opt-in Wi-Fi/cellular acceleration, safe fallback, bounded buffering/cache, resumable downloads and network diagnostics. Kotlin retains Android lifecycle, permissions, network callbacks and UI. Never bypass VPN/proxy, roaming, Data Saver or user network policy. Local casting remains on LAN.

Develop on one experimental PR. Keep stable apps unchanged until tests, device measurements and owner release approval. Implement independently of Maglev; verify licenses before reusing external code.

The experimental Android adapter, shared Rust policy/JNI, platform HTTPS, verified transfers, diagnostics and optional LAN parser have automated release gates. See [Android adapter](android/README.md) and [roadmap](ROADMAP.md) for scope and remaining validation.

### Experimental adaptive network selection

The bounded dependency-free Rust selector consumes only actual verified payload
goodput, time to final response headers and classified retryable transport failure.
It does not request networks, generate probes, store network identities or modify
Android network/trust policy. A caller must revalidate platform eligibility,
consent, quotas and lifecycle before executing any recommendation; strict
preferences and restrictions override confidence. Measurements expire after 60
seconds; promotions require multiple samples, fresh evidence and a 10-second
dwell. No native engine means conservative Wi-Fi/default-only fallback.

The verified updater uses this selector in place of blind alternating cellular
segments. Wi-Fi remains the mandatory validated unmetered anchor; cellular is
optional and consented, no more than half of cumulative scheduled payload
(including overrun sentinel), with durable reservations and no refund unchanged.
Learning uses only already-needed segments, no probe traffic. Unknown or
unhelpful cellular performance leaves assignment on Wi-Fi. Completed segments
and final-header timing are advisory only; trust rejection, invalid responses,
rate limiting and cancellation are never treated as successful measurements.
Typed route/reason diagnostic buckets contain no URLs, identifiers or credentials.
Physical-radio energy and throughput gains remain unmeasured.

The selector now postpones secondary warmup when even the first fresh Wi-Fi sample meets the requested throughput. In auto mode a consistently useful asymmetric secondary can offer partial relief when Wi-Fi is at least 10% below target and effective secondary score is at least 30% of Wi-Fi. This is an advisory scheduling heuristic, not a measurement of combined throughput; host policy, durable quotas, distinct observations and dwell still apply. Recovery to sufficient Wi-Fi can immediately retire a learned mobile/dual choice. No VPN service, tunnel, process binding or relay is introduced.
