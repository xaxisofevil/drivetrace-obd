"""
Copies the freshly built debug APK to the ingest server's release folder and writes latest.json,
which the app's Settings > Updates reads. Run on the machine that builds the APK (ericpc), after
`gradlew assembleDebug`:

    python scripts/publish_apk.py

versionCode is the git commit count, the same number app/build.gradle.kts bakes into the APK, so
the two always agree. Every APK must come from the same machine's debug key, or the phone refuses
to install it over the old one.
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APK = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
# Same variable the server reads, so a build made in a separate worktree still publishes to the
# folder the running server serves.
RELEASES = Path(os.environ.get("DRIVETRACE_RELEASE_DIR", ROOT / "server" / "app_releases"))


def main() -> int:
    if not APK.is_file():
        print(f"no APK at {APK}; run gradlew assembleDebug first")
        return 1
    count = int(subprocess.check_output(["git", "rev-list", "--count", "HEAD"], cwd=ROOT, text=True).strip())
    name = subprocess.check_output(["git", "describe", "--always", "--dirty"], cwd=ROOT, text=True).strip()
    RELEASES.mkdir(exist_ok=True)
    target = RELEASES / f"drivetrace-{count}.apk"
    shutil.copy2(APK, target)
    meta = {
        "versionCode": count,
        "versionName": f"0.1.0-{name}",
        "sha256": hashlib.sha256(target.read_bytes()).hexdigest(),
        "size": target.stat().st_size,
        "apk": target.name,
    }
    (RELEASES / "latest.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    for old in sorted(RELEASES.glob("drivetrace-*.apk"))[:-3]:  # keep the newest three
        old.unlink()
    print(json.dumps(meta, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
