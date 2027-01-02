#!/usr/bin/env python3
"""Build a minimal managed surface from the same full-library source files."""
import pathlib
import re
import shutil
import sys

FILES = ("AdaptiveNetworkSelector.kt", "AndroidVerifiedUpdateTransfer.kt",
         "ArneDiagnostics.kt", "ArneTelemetry.kt", "Budget.kt",
         "VerifiedUpdateTransfer.kt", "UpdateValidationNative.kt", "CopyExact.kt")
METHODS = {"adaptiveObserveNative", "adaptiveSelectNative", "hash", "reserve",
           "updateShareNative", "validate"}
ABIS = {"arm64-v8a": "aarch64-linux-android",
        "armeabi-v7a": "armv7-linux-androideabi",
        "x86": "i686-linux-android", "x86_64": "x86_64-linux-android"}

def slim_core(source):
    object_start = source.index("internal object RustCore {")
    object_end = source.index("\n}", object_start)
    prefix = source[:object_start]
    body = source[object_start:object_end]
    pieces = re.split(r"(?m)^    @JvmStatic external fun ", body)
    if len(pieces) < 2:
        raise ValueError("RustCore declarations missing")
    names = set()
    kept = [pieces[0]]
    for declaration in pieces[1:]:
        name = declaration.split("(", 1)[0]
        if name in METHODS:
            if name in names:
                raise ValueError("Duplicate JNI declaration")
            names.add(name)
            kept.append("    @JvmStatic external fun " + declaration.rstrip() + "\n")
    if names != METHODS:
        raise ValueError(f"Missing updater JNI declarations: {METHODS - names}")
    return prefix + "".join(kept).rstrip() + "\n}\n"

def stage(shared, sources, jni, target):
    for directory in (sources, jni):
        if directory.exists():
            shutil.rmtree(directory)
        directory.mkdir(parents=True)
    package = sources / "dev/n2k02/networkcore"
    package.mkdir(parents=True)
    for name in FILES:
        shutil.copyfile(shared / name, package / name)
    (package / "RustCore.kt").write_text(slim_core((shared / "RustCore.kt").read_text()), encoding="utf-8")
    for abi, triple in ABIS.items():
        library = target / triple / "release/libn2k02_network_jni.so"
        if not library.is_file() or library.stat().st_size == 0:
            raise ValueError(f"Missing native binary for {abi}")
        (jni / abi).mkdir()
        shutil.copyfile(library, jni / abi / library.name)

if __name__ == "__main__":
    stage(*(pathlib.Path(arg) for arg in sys.argv[1:]))
