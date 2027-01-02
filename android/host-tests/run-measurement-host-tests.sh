#!/usr/bin/env bash
# Linux x86_64 host CI: actual production android-jni crate + Kotlin adapters.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
if [ "$#" -gt 0 ]; then root="$(cd "$1" && pwd)"; else root="$(cd "$here/../.." && pwd)"; fi
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
src="$root/android/core/src/main/java/dev/n2k02/networkcore"
compiler_sha256=c6e9e2636889828e19c8811d5ab890862538c89dc2a3101956dfee3c2a8ba6b1
if [[ -v ARNE_LOCAL_VERIFIED_KOTLINC ]]; then
  # Local developer use only; CI downloads and verifies the pinned release.
  kotlinc="$ARNE_LOCAL_VERIFIED_KOTLINC"
else
  curl --fail --location --retry 2 --max-time 240 \
    https://github.com/JetBrains/kotlin/releases/download/v2.1.10/kotlin-compiler-2.1.10.zip \
    -o "$work/kotlin.zip"
  printf '%s  %s\n' "$compiler_sha256" "$work/kotlin.zip" | sha256sum -c -
  unzip -q "$work/kotlin.zip" -d "$work"
  kotlinc="$work/kotlinc/bin/kotlinc"
fi
export CARGO_TARGET_DIR="$work/target"
if [[ -v ARNE_LOCAL_CARGO ]]; then
  "$ARNE_LOCAL_CARGO" build --locked --release --manifest-path "$root/android-jni/Cargo.toml"
else
  cargo +1.85.1 build --locked --release --manifest-path "$root/android-jni/Cargo.toml"
fi
test -f "$CARGO_TARGET_DIR/release/libn2k02_network_jni.so"
"$kotlinc" "$here/RustCoreHostFixture.kt" "$src/MeasurementLease.kt" \
  "$src/SpeedMeasurementTransport.kt" "$src/ArneTelemetry.kt" "$here/HostMeasurementTest.kt" \
  -include-runtime -d "$work/measurement.jar"
java -Djava.library.path="$CARGO_TARGET_DIR/release" -jar "$work/measurement.jar"
mkdir "$work/empty-native"
"$kotlinc" "$here/RustCoreHostFixture.kt" "$src/AdaptiveNetworkSelector.kt" "$here/AdaptiveSelectorHostTest.kt" \
    -include-runtime -d "$work/adaptive.jar"
java -Djava.library.path="$CARGO_TARGET_DIR/release" -jar "$work/adaptive.jar"
java -Djava.library.path="$work/empty-native" -jar "$work/adaptive.jar" fallback

"$kotlinc" "$here/RustCoreHostFixture.kt" "$src/MeasurementLease.kt" "$here/AvailabilityTest.kt" \
  -include-runtime -d "$work/unavailable.jar"
java -Djava.library.path="$work/empty-native" -jar "$work/unavailable.jar"


# JDK-only HTTPS fixture: Android unit-test boot classpath intentionally omits
# jdk.httpserver. Compile the actual pure production transfer implementation.
curl --fail --location --retry 2 --max-time 60 https://repo.maven.apache.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar -o "$work/junit.jar"
curl --fail --location --retry 2 --max-time 60 https://repo.maven.apache.org/maven2/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar -o "$work/hamcrest.jar"
printf '%s  %s\n' 8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3 "$work/junit.jar" 66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9 "$work/hamcrest.jar" | sha256sum -c -
"$kotlinc" "$src/VerifiedUpdateTransfer.kt" "$here/VerifiedUpdateTransferTest.kt" \
    -classpath "$work/junit.jar:$work/hamcrest.jar" -include-runtime -d "$work/update-tests.jar"
java --add-modules jdk.httpserver -cp "$work/update-tests.jar:$work/junit.jar:$work/hamcrest.jar" \
    org.junit.runner.JUnitCore dev.n2k02.networkcore.VerifiedUpdateTransferTest
