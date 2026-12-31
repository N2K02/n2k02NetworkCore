#!/usr/bin/env bash
# Verify exact packaged classes.jar and separate test-only host JNI fixture together.
set -euo pipefail
cd "$(dirname "$0")"
if [ "$#" != 2 ]; then echo "Usage: test-packed-host.sh AAR HOST_FIXTURE_JAR" >&2; exit 2; fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 - "$1" "$2" "$tmp" <<'PY'
import sys,zipfile
from pathlib import Path
aar,fixture,out=sys.argv[1:]
with zipfile.ZipFile(aar) as z: Path(out,"classes.jar").write_bytes(z.read("classes.jar"))
with zipfile.ZipFile(fixture) as z:
    assert set(z.namelist())=={"libn2k02_networkcore_lan.so","META-INF/LICENSE-n2k02-MIT.txt","META-INF/LICENSE-jni-sys-MIT.txt"}
    b=z.read("libn2k02_networkcore_lan.so")
    assert len(b)<64*1024 and b.startswith(b"\x7fELF")
    Path(out,"libn2k02_networkcore_lan.so").write_bytes(b)
PY
mkdir -p "$tmp/classes" "$tmp/empty"
javac --release 17 -cp "$tmp/classes.jar" -d "$tmp/classes" tests/java/ServerRangeParity.java
java -Xcheck:jni -Djava.library.path="$tmp" -cp "$tmp/classes.jar:$tmp/classes" ServerRangeParity
java -Xcheck:jni -Djava.library.path="$tmp/empty" -cp "$tmp/classes.jar:$tmp/classes" ServerRangeParity missing
