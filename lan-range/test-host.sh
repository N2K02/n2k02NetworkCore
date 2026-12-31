#!/usr/bin/env bash
# Standalone host JVM JNI contract; no Android SDK needed.
set -euo pipefail
cd "$(dirname "$0")"
cargo test --locked
cargo test --locked --release
cargo build --manifest-path jni/Cargo.toml --locked --release
mkdir -p host-build/classes host-build/empty
javac --release 17 -d host-build/classes android/library/src/main/java/dev/n2k02/networkcore/lan/ServerRange.java tests/java/ServerRangeParity.java
java -Xcheck:jni -Djava.library.path="$PWD/jni/target/release" -cp host-build/classes ServerRangeParity
java -Xcheck:jni -Djava.library.path="$PWD/host-build/empty" -cp host-build/classes ServerRangeParity missing
