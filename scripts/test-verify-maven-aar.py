"""Synthetic remote verification cases; no registry access or real credentials."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("verify-maven-aar.sh").resolve()
URL = "https://maven.pkg.github.com/N2K02/n2k02NetworkCore/dev/n2k02/networkcore/test.aar"

class VerifyMavenAarTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.aar = root / "test.aar"
        self.aar.write_bytes(b"PK synthetic aar")
        fake = root / "curl"
        fake.write_text("""#!/usr/bin/env python3
import os, pathlib, sys
args = sys.argv[1:]
for flag in ("--location", "--fail", "--proto", "--proto-redir", "--max-redirs"):
    assert flag in args, flag
assert args[args.index("--proto") + 1] == "=https"
assert args[args.index("--proto-redir") + 1] == "=https"
assert "--location-trusted" not in args
assert args[args.index("--write-out") + 1] == "%{http_code}"
pathlib.Path(args[args.index("--output") + 1]).write_bytes(os.environ["MOCK_BODY"].encode())
print(os.environ["MOCK_STATUS"], end="")
sys.exit(int(os.environ["MOCK_EXIT"]))
""")
        fake.chmod(0o755)
        self.env = dict(os.environ, PATH=str(root) + ":" + os.environ["PATH"],
                        GITHUB_ACTOR="synthetic-user", GITHUB_TOKEN="synthetic-token")
    def run_case(self, status="200", body="PK synthetic aar", exit_code="0", url=URL):
        return subprocess.run(["bash", str(SCRIPT), str(self.aar), url],
                              env=dict(self.env, MOCK_STATUS=status, MOCK_BODY=body, MOCK_EXIT=exit_code),
                              capture_output=True).returncode
    def test_accept_exact_final_response(self):
        self.assertEqual(self.run_case(), 0)
    def test_reject_redirect_body_or_non_200(self):
        self.assertNotEqual(self.run_case(status="302"), 0)
        self.assertNotEqual(self.run_case(status="206"), 0)
        self.assertNotEqual(self.run_case(status="200", body="wrong"), 0)
    def test_reject_transport_failure_and_wrong_origin(self):
        self.assertNotEqual(self.run_case(exit_code="22"), 0)
        self.assertNotEqual(self.run_case(url="https://example.invalid/test.aar"), 0)

if __name__ == "__main__":
    unittest.main()
