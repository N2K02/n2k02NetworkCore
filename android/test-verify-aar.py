import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest
from zipfile import ZipFile
spec = importlib.util.spec_from_file_location("verify_aar", Path(__file__).with_name("verify-aar.py"))
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

def elf(abi, alignment=16384, address=0):
    cls, machine = mod.ABIS[abi]
    data = bytearray(128)
    data[:6] = b"\x7fELF" + bytes([cls, 1])
    struct.pack_into("<HH", data, 16, 3, machine)
    if cls == 2:
        struct.pack_into("<Q", data, 32, 64)
        struct.pack_into("<HH", data, 54, 56, 1)
        struct.pack_into("<I", data, 64, 1)
        struct.pack_into("<QQ", data, 72, 0, address)
        struct.pack_into("<Q", data, 112, alignment)
    else:
        struct.pack_into("<I", data, 28, 52)
        struct.pack_into("<HH", data, 42, 32, 1)
        struct.pack_into("<I", data, 52, 1)
    return data

class VerifyTests(unittest.TestCase):
    def test_valid_and_wrong_machine(self):
        for abi in mod.ABIS:
            mod.verify_elf(elf(abi), abi)
        with self.assertRaises(ValueError): mod.verify_elf(elf("arm64-v8a"), "x86_64")
    def test_alignment_and_congruence(self):
        for abi in ("arm64-v8a", "x86_64"):
            with self.assertRaises(ValueError): mod.verify_elf(elf(abi, 4096), abi)
            with self.assertRaises(ValueError): mod.verify_elf(elf(abi, address=4096), abi)
            with self.assertRaises(ValueError): mod.verify_elf(elf(abi)[:64], abi)
    def test_exact_archive(self):
        for missing, extra, expected in [(False,False,True),(True,False,False),(False,True,False)]:
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp)/"test.aar"
                with ZipFile(path,"w") as z:
                    for abi in mod.ABIS:
                        if missing and abi == "x86": continue
                        z.writestr(f"jni/{abi}/{mod.LIB}", elf(abi))
                    if extra: z.writestr("jni/arm64-v8a/libn2k02_native_tls_lab.so", b"")
                if expected: mod.verify_aar(path)
                else:
                    with self.assertRaises(ValueError): mod.verify_aar(path)
if __name__ == '__main__': unittest.main()
