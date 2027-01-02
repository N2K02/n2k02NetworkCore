#!/usr/bin/env python3
"""Package the exact host-tested Linux x86_64 JNI binary as test-only Maven fixture."""
import hashlib,platform,sys,zipfile
from pathlib import Path
ROOT=Path(__file__).resolve().parent
LIB="libn2k02_networkcore_lan.so"
if platform.system()!="Linux" or platform.machine()!="x86_64":
    raise SystemExit("Linux x86-64 host fixture required")
if len(sys.argv)!=2: raise SystemExit("Usage package-host.py HOST_FIXTURE_JAR")
binary=ROOT/"jni/target/release"/LIB
payload=binary.read_bytes()
assert payload.startswith(b"\x7fELF") and len(payload)<64*1024
destination=Path(sys.argv[1]); destination.parent.mkdir(parents=True,exist_ok=True)
entries={LIB:payload,"META-INF/LICENSE-n2k02-MIT.txt":(ROOT/"LICENSE").read_bytes(),
         "META-INF/LICENSE-jni-sys-MIT.txt":(ROOT/"licenses/jni-sys-0.4.1-MIT.txt").read_bytes()}
with zipfile.ZipFile(destination,"w",zipfile.ZIP_DEFLATED) as z:
    for name,data in sorted(entries.items()):
        info=zipfile.ZipInfo(name,(1980,1,1,0,0,0));info.compress_type=zipfile.ZIP_DEFLATED
        z.writestr(info,data)
with zipfile.ZipFile(destination) as z:
    assert z.testzip() is None and set(z.namelist())==set(entries)
    assert z.read(LIB)==payload
print(f"Test-only host fixture {destination.stat().st_size} bytes; SHA256 {hashlib.sha256(destination.read_bytes()).hexdigest()}")
