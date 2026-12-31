#!/usr/bin/env python3
"""Build only the optional LAN JNI library with pinned NDK and verify every ELF."""
import os, platform, shutil, subprocess, sys
from pathlib import Path

ROOT=Path(__file__).resolve().parent
NDK_VERSION="28.2.13676358"
LIB="libn2k02_networkcore_lan.so"
SYMBOL="Java_dev_n2k02_networkcore_lan_ServerRange_parseNative"
ABIS={
    "arm64-v8a": ("aarch64-linux-android","aarch64-linux-android26"),
    "armeabi-v7a": ("armv7-linux-androideabi","armv7a-linux-androideabi26"),
    "x86_64": ("x86_64-linux-android","x86_64-linux-android26"),
}
def build(output: Path):
    sdk=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk: raise SystemExit("Set ANDROID_HOME or ANDROID_SDK_ROOT")
    ndk=Path(sdk)/"ndk"/NDK_VERSION
    if f"Pkg.Revision = {NDK_VERSION}" not in (ndk/"source.properties").read_text():
        raise SystemExit("Unexpected Android NDK")
    host={"Linux":"linux-x86_64"}.get(platform.system())
    if not host: raise SystemExit("LAN AAR reference build requires Linux x86-64")
    tool=ndk/"toolchains"/"llvm"/"prebuilt"/host/"bin"
    readelf=tool/"llvm-readelf"
    target_dir=output.parent/"cargo-android"
    for abi,(target,clang_prefix) in ABIS.items():
        env=os.environ.copy()
        env["CARGO_TARGET_"+target.replace("-","_").upper()+"_LINKER"]=str(tool/(clang_prefix+"-clang"))
        env["CARGO_TARGET_"+target.replace("-","_").upper()+"_RUSTFLAGS"]=" ".join([
            "-C link-arg=-Wl,-z,max-page-size=16384",
            "-C link-arg=-Wl,-z,common-page-size=16384",
            "-C link-arg=-Wl,--no-undefined",
        ])
        subprocess.run(["cargo","build","--locked","--release","--manifest-path",str(ROOT/"jni"/"Cargo.toml"),
                        "--target",target,"--target-dir",str(target_dir)],check=True,cwd=ROOT,env=env)
        binary=target_dir/target/"release"/LIB
        elf=subprocess.check_output([str(readelf),"-lW",str(binary)],text=True)
        loads=[l.split()[-1] for l in elf.splitlines() if l.lstrip().startswith("LOAD ")]
        if not loads or any(int(a,0)<16384 for a in loads):
            raise SystemExit(f"{abi}: load segments not 16 KiB aligned: {loads}")
        symbols=subprocess.check_output([str(readelf),"--dyn-syms","-W",str(binary)],text=True)
        if not any(l.split() and l.split()[-1]==SYMBOL and "GLOBAL DEFAULT" in l for l in symbols.splitlines()):
            raise SystemExit(f"{abi}: missing native ABI")
        if binary.stat().st_size>64*1024: raise SystemExit(f"{abi}: LAN parser payload unexpectedly large")
        destination=output/abi/LIB
        destination.parent.mkdir(parents=True,exist_ok=True)
        shutil.copy2(binary,destination)
        print(f"{abi}: {destination.stat().st_size} bytes; 16 KiB LOAD segments, JNI symbol verified")
if __name__=="__main__":
    if len(sys.argv)!=2: raise SystemExit("Usage: build-android.py JNILIBS_OUTPUT")
    build(Path(sys.argv[1]).resolve())
