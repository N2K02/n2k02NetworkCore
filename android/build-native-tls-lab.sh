#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
bash android/build-native.sh
ndk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK required}}/ndk/28.2.13676358"
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$bin/x86_64-linux-android26-clang"
export CC_aarch64_linux_android="$bin/aarch64-linux-android26-clang"
export CC_x86_64_linux_android="$bin/x86_64-linux-android26-clang"
export AR_aarch64_linux_android="$bin/llvm-ar"
export AR_x86_64_linux_android="$bin/llvm-ar"
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
for pair in aarch64-linux-android:arm64-v8a x86_64-linux-android:x86_64; do
  target="${pair%:*}"; abi="${pair#*:}"
  cargo +1.85.1 build --locked --release --manifest-path android-tls-lab/Cargo.toml --target "$target"
  cp "android-tls-lab/target/$target/release/libn2k02_native_tls_lab.so" "android/core/src/main/jniLibs/$abi/"
done
# The pinned Android verifier crate distributes its matching Kotlin AAR.
# Embed its classes as a local JAR inside our separate lab AAR, never resolve a dynamic Maven version.
cargo +1.85.1 metadata --locked --format-version 1 --filter-platform aarch64-linux-android --manifest-path android-tls-lab/Cargo.toml > /tmp/n2k02-tls-metadata.json
python3 - <<'PY'
import json, pathlib, zipfile, io
metadata=json.load(open('/tmp/n2k02-tls-metadata.json'))
pkg=next(p for p in metadata['packages'] if p['name']=='rustls-platform-verifier-android' and p['version']=='0.1.1')
root=pathlib.Path(pkg['manifest_path']).parent
aars=list((root/'maven').rglob('*.aar'))
assert len(aars)==1, aars
with zipfile.ZipFile(aars[0]) as aar:
    jar=aar.read('classes.jar')
    with zipfile.ZipFile(io.BytesIO(jar)) as classes:
        assert any(x.startswith('org/rustls/platformverifier/') for x in classes.namelist())
    # Fail rather than silently omit resources/native binaries from a changed verifier.
    assert not any(x.startswith(('res/','jni/','assets/','libs/')) and not x.endswith('/') for x in aar.namelist())
out=pathlib.Path('android/core/libs/rustls-platform-verifier.jar')
out.parent.mkdir(parents=True,exist_ok=True);out.write_bytes(jar)
PY

mkdir -p android/core/src/main/assets/arne-licenses
cp android/tls-lab-notices.txt android/core/src/main/assets/arne-licenses/native-tls-lab.txt
