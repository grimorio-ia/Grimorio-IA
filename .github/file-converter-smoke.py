import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

DEST = Path("build/file-converter-captures")
DEST.mkdir(parents=True, exist_ok=True)
PACKAGE = "app.mihon.remote.dev"
MAIN = PACKAGE + "/eu.kanade.tachiyomi.ui.main.MainActivity"


def adb(*args, data=None):
    return subprocess.run(
        ["adb", *args], input=data, capture_output=True, check=True, timeout=120
    ).stdout


def wait_text(text, label):
    for _ in range(14):
        adb("shell", "uiautomator", "dump", "/sdcard/converter-window.xml")
        raw = adb("exec-out", "cat", "/sdcard/converter-window.xml")
        (DEST / (label + ".xml")).write_bytes(raw)
        for element in ET.fromstring(raw).iter("node"):
            if text in (element.attrib.get("text"), element.attrib.get("content-desc")):
                return element
        time.sleep(1)
    raise AssertionError(f"Missing text {text!r}")


def tap(text, label):
    rect = wait_text(text, label).attrib["bounds"]
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", rect))
    adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))


def capture(label):
    (DEST / (label + ".png")).write_bytes(adb("exec-out", "screencap", "-p"))


apk = Path("app/build/outputs/apk/debug/app-x86_64-debug.apk")
test_apk, = Path("app/build/outputs/apk/androidTest/debug").glob("*.apk")
adb("install", "-g", str(apk))
adb("shell", "wm", "size", "720x1600")
adb("shell", "wm", "density", "320")
adb("shell", "input", "keyevent", "82")
preferences = b"""<?xml version="1.0" encoding="utf-8"?>
<map>
 <boolean name="__APP_STATE_onboarding_complete" value="true"/>
 <boolean name="__APP_STATE_donation_campaign_shown" value="true"/>
</map>
"""
adb("shell", "-T", f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/{PACKAGE}_preferences.xml'", data=preferences)
try:
    adb("shell", "am", "start", "-W", "-n", MAIN)
    tap("AI Converter", "library")
    wait_text("Choose files", "phone")
    capture("phone")
    adb("shell", "cmd", "uimode", "night", "yes")
    wait_text("Choose files", "phone-dark")
    capture("phone-dark")
    adb("shell", "wm", "size", "1200x1600")
    wait_text("Choose files", "tablet")
    capture("tablet")
    tap("Choose files", "opened-picker")
    time.sleep(2)
    capture("picker")
    adb("shell", "input", "keyevent", "BACK")
    wait_text("Choose files", "back-from-picker")
    adb("install", "-g", str(test_apk))
    adb("shell", "am", "force-stop", PACKAGE)
    output = adb(
        "shell", "am", "instrument", "-w", "-e", "class",
        "eu.kanade.tachiyomi.ui.converter.ConverterAndroidSmokeTest",
        PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner",
    )
    (DEST / "converter-instrumentation.txt").write_bytes(output)
    assert b"OK (2 tests)" in output, output.decode()
finally:
    (DEST / "android-runtime.txt").write_bytes(adb("logcat", "-d", "-s", "AndroidRuntime:E", "TestRunner:I"))
