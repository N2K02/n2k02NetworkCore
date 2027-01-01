# First stable NetworkCore release

Candidate Maven version: `0.1.0`. Keep only one experimental PR, with no
automatic stable publishing on a push or merge.

## Release scope and limitations

Promote the ordinary platform-trust Android core (four ABIs), optional LAN
range-parser AAR (three ABIs) and its test-only Linux host JAR from the exact
CI-tested experimental version. The independent native TLS laboratory is not
published as stable. Android network policy, permissions, consent and quotas
remain host-owned. Dual-radio throughput, energy savings and device-specific
performance are not guaranteed; experimental optimizations must remain
explicitly gated by consumers. No transparent single-connection bonding claim.

## Required before approval

- Normal and optional LAN exact candidate PR and experimental push workflows
  green, including normal release 4 KiB/16 KiB emulator and optional LAN smoke;
  four ordinary ELF ABIs, package identity and exact Maven AAR checksums.
- Verify released consumer APKs using the exact candidate (including Updater,
  AIDX, foreground streaming/measurements and optional LAN), not merely
  compilation. Test real Android ARM64 including Wi-Fi/mobile, cancellation,
  network transitions, fallback, consent/quota and battery/thermal behavior;
  document untested combinations rather than claim them stable. Do not
  activate native TLS until separate trust parity is proven.
- Owner approves exact final candidate and stable release scope; mark the
  existing draft PR ready and merge to main only after approval.

## Promotion

Run **Promote verified NetworkCore stable** manually from main after approval
and device validation. Supply version, full experimental candidate SHA and
the four successful exact-source run IDs (core push, LAN push, core PR, LAN PR).
The workflow rejects a different main source tree, stale main, wrong workflow
or branch, incomplete CI, unsigned-off device validation or a differing
existing stable artifact. It downloads the original experimental artifacts,
re-verifies normal AAR ELF/ABI layout, compares each SHA-256 with authenticated
experimental Maven readback, copies the same bytes to stable Maven coordinates
and reads their digests back. It never promotes the native TLS lab. The stable
artifact coordinates are `dev.n2k02:networkcore:0.1.0`,
`dev.n2k02:networkcore-lan:0.1.0` and
`dev.n2k02:networkcore-lan-host-linux-x86_64:0.1.0`.

If publication is interrupted after one artifact, retry with the same approved
inputs. Identical already published artifacts are skipped; differing bytes
fail closed. Verify all three readbacks before declaring the release complete.
Only then repin consumers to the stable version and its exact AAR digest in
their existing experimental PRs and repeat their signed gates.
