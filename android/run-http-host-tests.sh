#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes"
compiler=(javac)
if ! command -v javac >/dev/null; then
  compiler=(java -m jdk.compiler/com.sun.tools.javac.Main)
fi
# A real JDK supports --release; a stripped local JRE may only retain its compiler module.
if ! "${compiler[@]}" --release 8 -d "$work/classes" "$root/core/src/main/java/dev/n2k02/networkcore/ArneHttp.java" "$root/core/src/main/java/dev/n2k02/networkcore/ArnePassiveMeter.java" "$root/core/src/main/java/dev/n2k02/networkcore/ArnePassiveNative.java"; then
  "${compiler[@]}" -source 8 -target 8 -d "$work/classes" "$root/core/src/main/java/dev/n2k02/networkcore/ArneHttp.java" "$root/core/src/main/java/dev/n2k02/networkcore/ArnePassiveMeter.java" "$root/core/src/main/java/dev/n2k02/networkcore/ArnePassiveNative.java"
fi
"${compiler[@]}" --add-modules jdk.httpserver -cp "$work/classes" -d "$work/classes" "$root/host-tests/dev/n2k02/networkcore/ArneHttpLoopbackTest.java" "$root/host-tests/dev/n2k02/networkcore/ArnePassiveMeterTest.java"
keytool -genkeypair -alias fixture -keyalg RSA -keysize 2048 -keystore "$work/fixture.p12" -storetype PKCS12 -storepass test-only-password -keypass test-only-password -validity 2 -dname CN=localhost -ext SAN=dns:localhost -noprompt
java --add-modules jdk.httpserver -cp "$work/classes" dev.n2k02.networkcore.ArneHttpLoopbackTest "$work/fixture.p12"
java -cp "$work/classes" dev.n2k02.networkcore.ArnePassiveMeterTest

# Explicit host JNI build is required in CI; fallback-only remains useful on systems without Rust.
if [[ -n "${ARNE_NATIVE_TEST_LIBRARY_PATH:-}" ]]; then
  java -Djava.library.path="$ARNE_NATIVE_TEST_LIBRARY_PATH" -cp "$work/classes" dev.n2k02.networkcore.ArnePassiveMeterTest native
fi
