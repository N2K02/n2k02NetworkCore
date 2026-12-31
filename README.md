# n2k02NetworkCore

Shared modular Rust networking core for N2K02 Android apps. Experimental; not yet an Android dependency or a released library.

Goals: adaptive parallel HTTP range transfers, opt-in Wi-Fi/cellular acceleration, safe fallback, bounded buffering/cache, resumable downloads and network diagnostics. Kotlin retains Android lifecycle, permissions, network callbacks and UI. Never bypass VPN/proxy, roaming, Data Saver or user network policy. Local casting remains on LAN.

Develop on one experimental PR. Keep stable apps unchanged until tests, device measurements and owner release approval. Implement independently of Maglev; verify licenses before reusing external code.

Current prototype: `cargo test` checks pure Rust policy and range planning. See ROADMAP.md for pending work.
