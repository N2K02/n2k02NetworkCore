# Experimental integration plan

- [x] Transport-independent policy, bounded range planner and worker adjustment primitives.
- [ ] Android network handles, per-socket routing and DNS, safe JNI bridge, immediate cancellation, persistent quota accounting.
- [ ] HTTP transport with TLS, range validation, retry and resume, bounded buffers, cache, and network metrics.
- [ ] Android AAR distribution with pinned versions, ARM64 and x86_64, 16 KiB ELF alignment, license notices and CI/device benchmarks.
- [ ] AIDX: integrate with SwiftSource/Brain, streaming and offline transfer.
- [ ] SpeedTester: explicit per-network and combined measurements, data caps.
- [ ] n2k02updater: retain all signature/digest/version checks, safe fallback and opt-in acceleration. Other apps inherit through tested updater release.
- [ ] MRadio: low-power reconnection and buffer adaptation; no unnecessary dual-radio use.
- [ ] AAYoutube: native controlled transports only; preserve WebView and Android Auto isolation.
- [ ] MovieTogether and PixelCast: LAN streaming performance, no cellular routing of LAN traffic.
- [ ] NetSpeed: passive per-network metrics within Android permissions; PBar: transfer estimation only.

Existing experimental PRs must be reused, never push over active assistants' work, never merge stable without explicit owner approval. No full Android engine or consuming app integration is claimed by this initial scaffold.

Additional experimental primitives: strict response metadata, work leasing, bounded body staging and resume journal encoding/validation. These are not an operational Android downloader; persistent file ownership, HTTP transport, identity/digest verification, atomic publication and Android routing still require integration.

Android transport prototype: `android-socket/` is an isolated Rust crate exposing per-network DNS and TCP socket binding, with bounded TCP connection timeouts and no process-wide binding. The core network generation gate prevents stale results from being accepted. The native prototype is not wired to Kotlin, TLS, cancellation of open sockets or an app; do not enable cellular transfers with it yet.

Experimental Android AAR: JNI calls Rust for range planning and response validation; Android's platform HTTPS stack is selected to avoid a second TLS implementation and preserve system certificate trust. Explicit-network range fetching with cancellation and staging is available as a low-level primitive, not an end-to-end boost downloader. No cellular opt-in UI, durable journal orchestration or app adoption yet.

## Shared ARNE implementation batch
- Implemented candidate modules: safe range worker policy, bounded/resumable finite transfer, generic platform HTTPS, passive counter sampling, explicit measurement leases, single-network live recovery, optional separate LAN range parser, bounded diagnostics.
- CI gates: four ordinary JNI ABI binaries, exact ELF and archive validation, locked Rust dependencies, host Rust/JNI/TLS fixtures, minified release consumer APK and verified 4 KiB / 16 KiB Android emulator execution. The isolated native TLS laboratory must compile and link; production trust parity remains a distinct requirement.
- Consumer status remains experimental. Verify the actual published Maven AAR/hash before integrating in the existing experimental app PRs. Never force native code into UI/platform callbacks or add unnecessary native libraries to offline apps; use the shared updater for appropriate download functionality.
- Real-device Wi-Fi/cellular behavior, thermal and battery measurements, Android certificate trust parity, release artifact and exact consumer checks remain necessary before stable rollout.
