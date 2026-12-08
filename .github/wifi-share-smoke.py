import subprocess
from pathlib import Path

APK = Path("app/build/outputs/apk/debug/app-x86_64-debug.apk")
TEST, = Path("app/build/outputs/apk/androidTest/debug").glob("*.apk")
DEST = Path("build/wifi-share-captures")
DEST.mkdir(parents=True, exist_ok=True)
PACKAGE = "app.mihon.remote.dev"
subprocess.run(["adb", "install", "-g", str(APK)], check=True, timeout=90)
subprocess.run(["adb", "install", "-g", str(TEST)], check=True, timeout=60)
result = subprocess.run(
    ["adb", "shell", "am", "instrument", "-w", "-e", "class",
     "eu.kanade.tachiyomi.ui.export.EpubCropAndroidTest",
     PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"],
    capture_output=True, check=True, timeout=260,
)
(DEST / "instrumentation.txt").write_bytes(result.stdout + result.stderr)
assert b"OK (1 test)" in result.stdout, result.stdout.decode()
