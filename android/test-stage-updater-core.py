#!/usr/bin/env python3
import importlib.util
import pathlib
import re
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("stage", ROOT / "stage-updater-core.py")
stage = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(stage)
SHARED = ROOT / "core/src/main/java/dev/n2k02/networkcore"
CORE = (SHARED / "RustCore.kt").read_text()

class StagingTest(unittest.TestCase):
    def test_exact_methods_and_multiline_signatures(self):
        generated = stage.slim_core(CORE)
        names = set(re.findall(r"@JvmStatic external fun (\w+)\(", generated))
        self.assertEqual(names, stage.METHODS)
        self.assertIn("expected: String): Boolean", generated)
        self.assertIn("remaining:Long,share:Int,warm:Boolean,inFlight:Boolean):Int", generated)
        self.assertNotIn("NativeTransferBridge", generated)
        self.assertNotIn("ByteSpan", generated)

    def test_reject_missing_or_duplicate_required_declaration(self):
        with self.assertRaises(ValueError):
            stage.slim_core(CORE.replace("fun hash(", "fun otherHash("))
        with self.assertRaises(ValueError):
            stage.slim_core(CORE.replace("    @JvmStatic external fun reserve(",
                "    @JvmStatic external fun hash(path: String): String?\n    @JvmStatic external fun reserve("))

    def test_exact_shared_files_and_abi_staging(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            src, jni, target = [root / name for name in ("src", "jni", "target")]
            src.mkdir()
            (src / "stale.kt").write_text("stale")
            for abi, triple in stage.ABIS.items():
                path = target / triple / "release/libn2k02_network_jni.so"
                path.parent.mkdir(parents=True)
                path.write_bytes(abi.encode())
            stage.stage(SHARED, src, jni, target)
            package = src / "dev/n2k02/networkcore"
            self.assertEqual({p.name for p in package.iterdir()}, set(stage.FILES) | {"RustCore.kt"})
            self.assertFalse((src / "stale.kt").exists())
            for name in stage.FILES:
                self.assertEqual((package / name).read_bytes(), (SHARED / name).read_bytes())
            for abi, triple in stage.ABIS.items():
                self.assertEqual((jni / abi / "libn2k02_network_jni.so").read_bytes(), abi.encode())
            (target / "x86_64-linux-android/release/libn2k02_network_jni.so").unlink()
            with self.assertRaises(ValueError):
                stage.stage(SHARED, src, jni, target)

if __name__ == "__main__":
    unittest.main()
