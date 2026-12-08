from pathlib import Path
import re
import subprocess
import time
from xml.etree import ElementTree


PACKAGE = "app.mihon.remote.dev"
MAIN = PACKAGE + "/eu.kanade.tachiyomi.ui.main.MainActivity"
DEST = Path("build/wifi-transfer-captures")
DEST.mkdir(parents=True, exist_ok=True)


def adb(*args, data=None):
    return subprocess.run(
        ["adb", *args], input=data, stdout=subprocess.PIPE, check=True, timeout=40
    ).stdout


def snapshot():
    result = adb("shell", "uiautomator", "dump", "/sdcard/wifi-ui.xml")
    if b"/sdcard/wifi-ui.xml" not in result:
        return None
    return adb("shell", "cat", "/sdcard/wifi-ui.xml")


def wait_text(text, label):
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        try:
            raw = snapshot()
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            raw = None
        if not raw:
            time.sleep(2)
            continue
        (DEST / (label + ".xml")).write_bytes(raw)
        for element in ElementTree.fromstring(raw).iter("node"):
            if text in (element.attrib.get("text"), element.attrib.get("content-desc")):
                return element
        time.sleep(1)
    raise AssertionError(f"Did not find {text!r}")


def capture(label):
    (DEST / (label + ".png")).write_bytes(adb("exec-out", "screencap", "-p"))


def tap(text, label):
    rect = wait_text(text, label).attrib["bounds"]
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", rect))
    adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))


def assert_foreground():
    status = adb("shell", "dumpsys", "activity", "services", PACKAGE).decode()
    assert "WifiTransferService" in status and "isForeground=true" in status, status


apk = Path("app/build/outputs/apk/debug/app-x86_64-debug.apk")
assert apk.is_file(), "Expected APK for x86_64"
adb("install", "-g", str(apk))
adb("shell", "wm", "size", "720x1600")
adb("shell", "wm", "density", "320")
adb("shell", "svc", "wifi", "enable")
adb("shell", "input", "keyevent", "82")
preferences = b'''<?xml version="1.0" encoding="utf-8"?>
<map>
  <boolean name="__APP_STATE_onboarding_complete" value="true"/>
  <boolean name="__APP_STATE_donation_campaign_shown" value="true"/>
</map>
'''
adb(
    "shell", "-T",
    f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/{PACKAGE}_preferences.xml'",
    data=preferences,
)
try:
    print(adb("shell", "am", "start", "-W", "-n", MAIN).decode())
    tap("Wi-Fi transfer", "library")
    wait_text("Nearby devices", "transfer-light")
    capture("transfer-light")
    adb("shell", "cmd", "uimode", "night", "yes")
    wait_text("Nearby devices", "transfer-dark")
    capture("transfer-dark")
    adb("shell", "wm", "size", "1200x1600")
    wait_text("Nearby devices", "transfer-wide")
    capture("transfer-wide")
    adb("shell", "wm", "size", "720x1600")
    tap("Make this device visible", "transfer-dark")
    wait_text("Visible and ready to receive", "receive-ready")
    capture("receive-ready")
    assert_foreground()
    adb("shell", "input", "keyevent", "HOME")
    time.sleep(2)
    assert_foreground()
    adb("shell", "cmd", "statusbar", "expand-notifications")
    wait_text("Visible and ready to receive", "background-notification")
    capture("background-notification")
    tap("Visible and ready to receive", "background-notification")
    wait_text("Receive", "reopened-receive")
    assert_foreground()
finally:
    capture("last-screen")
    (DEST / "android-runtime.txt").write_bytes(adb("logcat", "-d", "-s", "AndroidRuntime:E"))

test_apk, = Path("app/build/outputs/apk/androidTest/debug").glob("*.apk")
adb("install", "-g", str(test_apk))
adb("shell", "am", "force-stop", PACKAGE)
try:
    output = adb(
        "shell", "am", "instrument", "-w", "-e", "class", "dev.nooir.mangabridge.PreserveEpubImageSmokeTest",
        PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner",
    )
    (DEST / "export-instrumentation.txt").write_bytes(output)
    assert b"OK (2 tests)" in output, output.decode()
finally:
    (DEST / "export-android-runtime.txt").write_bytes(adb("logcat", "-d", "-s", "AndroidRuntime:E", "TestRunner:I"))
