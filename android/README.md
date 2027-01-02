# Experimental Android adapter
Build with JDK 17, Gradle 8.10.2, Android SDK 35, NDK 28.2.13676358, Rust 1.85.1: run bash android/build-native.sh then gradle -p android :core:testDebugUnitTest :core:assembleRelease from the repository root. Linux x86_64 build host. Normal AAR supports all four existing Android ABIs; native TLS laboratory remains isolated on ARM64/x86_64. Experimental builds are published only after CI.

RangePlanner delegates to the safe Rust planner through JNI. RangeTransfer uses Android Network.openConnection for HTTPS and platform trust, validates ranges through Rust, copies into a private temporary file and syncs it. The caller owns returned files and must validate final resource identity/integrity, prevent stale publication and delete staging files on cancellation. No redirect or credential support. No standalone background service or automatic network acquisition. Cancellation is best effort during blocking platform calls; do not enable cellular until policy coordination and persistent byte accounting are implemented. This adapter does not use the separate native TCP prototype. The AAR is experimental, not a finished downloader.

## Isolated updater-only Rust build
The JNI crate now has a default-enabled `extended` Cargo feature. Normal builds retain the full existing API and four-ABI AAR. Building the JNI crate with `--no-default-features` in a separate target directory retains only verified-update range validation, SHA-256, quota reservation and adaptive update routing (observe/select/share). Extended range planning, legacy downloads/cache, live recovery, passive counters and measurement JNI are excluded from that binary. CI compares exact JNI symbols and native library sizes on the host and all four Android ABIs and verifies 16 KiB alignment. The separate `:updater-core` AAR stages an allowlist of shared managed sources and exactly the six matching JNI declarations. Build with `gradle -p android -PupdaterNativeTarget=/path/to/isolated/target :updater-core:assembleRelease :updater-smoke:assembleRelease` after building and stripping all four isolated native binaries. CI checks the isolated managed class surface, four-ABI alignment, and minified exact-AAR native smoke on 4/16 KiB devices. Experimental push CI publishes the separately tested AAR as `dev.n2k02:networkcore-updater:0.1.0-exp-<12-character-commit>`, alongside the unchanged full coordinate `dev.n2k02:networkcore`. Publication checks that the slim artifact is smaller and reads back both AARs to verify byte identity. The two artifacts deliberately have the same package and native soname: **never resolve both in one APK**. The full artifact is the default for existing consumers. Updater-only hosts must explicitly select the slim coordinate and exclude/substitute the full transitive dependency, pin and verify the exact hash, and test the resolved compile/runtime graphs and minified updater. Do not use Gradle packaging pickFirst to mask duplicate native libraries. Hosts with playback, passive counters, or measurement functionality must retain the full artifact. No existing consumers are changed by this publication.

## ARNE shared experimental modules
The ordinary AAR is built for arm64-v8a, armeabi-v7a, x86 and x86_64. Android hosts own network permissions; only hosts that explicitly request secondary networks declare CHANGE_NETWORK_STATE. Verify the immutable experimental version and exact AAR SHA-256 before use. Native absence fails closed; no authentication or TLS fallback after rejection.

- Native range/worker policy, finite validated downloads, quota/cache, and single-default-network live recovery policy with Kotlin parity fallback.
- Controlled bounded HTTPS request adapter using Android platform TLS; typed failures, cancellation and privacy-safe diagnostics. No implicit cross-network routing, authenticated redirect, or retries.
- Passive Android counter arithmetic and fixed-schema diagnostic sampling. Payload metrics are application payload; active requests are logical requests, not kernel sockets; default path is not automatically attributed to Wi-Fi/mobile.
- Optional LAN server range parsing is published as a separate AAR in this same repository and has no network permission or client TLS payload.

CI requires the exact normal AAR, all four ELF ABIs with 16 KiB alignment, a minified binary-file consumer smoke APK and an Android emulator native-load check before experimental publication. The separate native TLS laboratory remains isolated; compile/link success does not establish Android trust parity, revocation, certificate policy or physical dual-radio behavior.

Measurement leases provide separately scoped foreground explicit Wi-Fi, mobile or combined speed-test sessions, bounded payload reservations and per-link counters for received, sent and server-acknowledged payload. They use platform HTTPS and network-bound socket/DNS APIs, not playback worker heuristics, and do not automatically acquire a secondary network without explicit host consent and budget.

Verified update transport uses publisher size and SHA-256, strict 206/strong validator preflight, bounded parallel segments, durable chunk identity and final digest verification. It reports only committed bytes, categorizes trust/cancellation/rate-limit/integrity failures, and supports a single full response without reopening when a server ignores Range. The host updater still verifies package, version and signing certificate before atomic APK publication. Secondary cellular spans require explicit foreground consent, current Android network policy and persisted payload reservations.

### Native passive arithmetic (next experimental increment)

The passive sampler now prefers an original dependency-free Rust arithmetic
module inside the existing core JNI binary. The caller still owns the route
snapshot and baseline; a single fixed output pair is reused, no native handles
or new polling/network/permissions. Missing or incompatible JNI symbol falls
back to the previous Java algorithm before baseline mutation. Android still owns
counter acquisition, network identity/capabilities, permissions and timers.
The VPN factor is the existing estimate, not measured split-route attribution.

A native-required host test compares 100,000 deterministic samples, bit-for-bit
floating output, state, windows and extreme counters against the managed path.
The existing AAR minified smoke tests now require the real native symbol and
check exact VPN sample output. Four-ABI compile and 4KiB/16KiB Android emulator
checks are required for publication. Stripped Linux x86_64 library comparison
is 452,880 B before/after, gzip -9 222,642 -> 222,842 B; this is not APK size,
Android CPU, RAM or battery evidence.
