#!/usr/bin/env python3
"""Verify the normal published AAR contains precisely all four expected JNI ABIs.
The TLS lab is independently built and must not leak into ordinary publication."""
import argparse
import struct
from zipfile import ZipFile

ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86": (1, 3), "x86_64": (2, 62)}
LIB = "libn2k02_network_jni.so"

def verify_elf(data, abi):
    elf_class, machine = ABIS[abi]
    if len(data) < (64 if elf_class == 2 else 52) or data[:4] != b"\x7fELF" or data[4:6] != bytes([elf_class, 1]):
        raise ValueError(f"{abi}: invalid ELF class or byte order")
    if struct.unpack_from("<HH", data, 16) != (3, machine):
        raise ValueError(f"{abi}: machine/type mismatch")
    is64 = elf_class == 2
    phoff = struct.unpack_from("<Q" if is64 else "<I", data, 32 if is64 else 28)[0]
    entsize, count = struct.unpack_from("<HH", data, 54 if is64 else 42)
    required = 56 if is64 else 32
    if not count or entsize < required or phoff + entsize * count > len(data):
        raise ValueError(f"{abi}: invalid program header bounds")
    loads = 0
    for i in range(count):
        h = phoff + i * entsize
        if struct.unpack_from("<I", data, h)[0] != 1:
            continue
        loads += 1
        if is64:
            offset, vaddr = struct.unpack_from("<QQ", data, h + 8)
            alignment = struct.unpack_from("<Q", data, h + 48)[0]
            if alignment < 16384 or alignment & (alignment - 1) or (offset - vaddr) % 16384:
                raise ValueError(f"{abi}: PT_LOAD not 16 KiB aligned")
    if not loads:
        raise ValueError(f"{abi}: missing PT_LOAD")

def verify_aar(path):
    with ZipFile(path) as z:
        expected = {f"jni/{abi}/{LIB}" for abi in ABIS}
        native = [x for x in z.namelist() if x.startswith("jni/") and x.endswith(".so")]
        if len(native) != len(expected) or set(native) != expected:
            raise ValueError(f"Unexpected or missing JNI entries: {native}")
        if any("rustls-platform-verifier" in x or x.endswith("/native-tls-lab.txt") for x in z.namelist()):
            raise ValueError("TLS laboratory verifier found in normal AAR")
        for abi in ABIS:
            verify_elf(z.read(f"jni/{abi}/{LIB}"), abi)
    print(f"Verified {len(ABIS)} JNI ABIs; 64-bit PT_LOAD alignment >= 16 KiB")

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("aar")
    verify_aar(parser.parse_args().aar)
