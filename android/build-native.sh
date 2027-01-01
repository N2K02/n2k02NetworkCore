#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
ndk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK required}}/ndk/28.2.13676358"
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$bin/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_I686_LINUX_ANDROID_LINKER="$bin/i686-linux-android26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$bin/x86_64-linux-android26-clang"
# Ordinary builds must not accidentally include a previous local TLS lab build.
rm -f android/core/src/main/jniLibs/{arm64-v8a,x86_64}/libn2k02_native_tls_lab.so \
  android/core/libs/rustls-platform-verifier.jar android/core/src/main/assets/arne-licenses/native-tls-lab.txt
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
for pair in aarch64-linux-android:arm64-v8a armv7-linux-androideabi:armeabi-v7a i686-linux-android:x86 x86_64-linux-android:x86_64; do
  target="${pair%:*}"; abi="${pair#*:}"
  cargo +1.85.1 build --locked --release --manifest-path android-jni/Cargo.toml --target "$target"
  out="android/core/src/main/jniLibs/$abi"
  mkdir -p "$out"
  source="android-jni/target/$target/release/libn2k02_network_jni.so"
  # Keep the original linked image for symbolication; ship only stripped ELF.
  cp "$source" "$out/"
  "$bin/llvm-strip" --strip-unneeded "$out/libn2k02_network_jni.so"
  "$bin/llvm-readelf" -lW "$out/libn2k02_network_jni.so" | awk '$1=="LOAD" {n++; if($NF!="0x4000") bad=1} END {exit(n==0 || bad)}'
  "$bin/llvm-nm" -D --defined-only "$source" | awk '{print $NF}' | sort > "$out/exports.before"
  "$bin/llvm-nm" -D --defined-only "$out/libn2k02_network_jni.so" | awk '{print $NF}' | sort > "$out/exports.after"
  cmp "$out/exports.before" "$out/exports.after"
  rm "$out/exports.before" "$out/exports.after"
  stat -c '%n %s bytes' "$source" "$out/libn2k02_network_jni.so"
done
