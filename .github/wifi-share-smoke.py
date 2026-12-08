import base64
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

DEST = Path("build/wifi-share-captures")
DEST.mkdir(parents=True, exist_ok=True)
PACKAGE = "app.mihon.remote.dev"
MAIN = PACKAGE + "/eu.kanade.tachiyomi.ui.main.MainActivity"
PHOTO = "grimorio-qa-photo.png"
RECEIVER = "emulator-5554"
SENDER = "emulator-5556"

def adb(device, *args, data=None, check=True):
    return subprocess.run(
        ["adb", "-s", device, *args], input=data, capture_output=True, check=check, timeout=75
    ).stdout

def capture(device, name):
    (DEST / (name + ".png")).write_bytes(adb(device, "exec-out", "screencap", "-p"))

def hierarchy(device, name):
    xml_path = "/data/local/tmp/grimorio-window.xml"
    adb(device, "shell", "rm", "-f", xml_path, check=False)
    adb(device, "shell", "uiautomator", "dump", xml_path, check=False)
    raw = adb(device, "exec-out", "cat", xml_path, check=False)
    (DEST / (name + ".xml")).write_bytes(raw)
    try:
        return list(ET.fromstring(raw).iter("node"))
    except ET.ParseError:
        return []

def wait_node(device, labels, name, seconds=20, resource_id=None):
    if isinstance(labels, str):
        labels = (labels,)
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        nodes = hierarchy(device, name)
        anr = next((node.attrib.get("text") for node in nodes
                    if node.attrib.get("text", "").endswith("isn't responding")), None)
        if anr in ("Pixel Launcher isn't responding", "System UI isn't responding"):
            action_label = "Wait" if anr.startswith("System UI") else "Close app"
            action = next((node for node in nodes if node.attrib.get("text") == action_label), None)
            if action is not None:
                tap_node(device, action)
                time.sleep(1)
                continue
        for node in nodes:
            if resource_id is not None and node.attrib.get("resource-id") != resource_id:
                continue
            if any(str(node.attrib.get(key, "")).lower() in [label.lower() for label in labels]
                   for key in ("text", "content-desc")):
                return node
        time.sleep(0.35)
    capture(device, name + "-missing")
    raise AssertionError(f"Missing {labels} on {device} at {name}")

def tap_node(device, node, hold=False):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    x, y = str((x1 + x2) // 2), str((y1 + y2) // 2)
    if hold:
        adb(device, "shell", "input", "swipe", x, y, x, y, "850")
    else:
        adb(device, "shell", "input", "tap", x, y)

def tap(device, labels, name, seconds=20, hold=False):
    tap_node(device, wait_node(device, labels, name, seconds), hold)

def start_app(device):
    adb(device, "shell", "am", "start", "-W", "-n", MAIN)
    wait_node(device, "Wi-Fi transfer", "library-" + device, 55)

def install(device, apk, width):
    adb(device, "install", "-g", str(apk))
    adb(device, "shell", "wm", "size", f"{width}x1600")
    adb(device, "shell", "wm", "density", "320")
    adb(device, "shell", "svc", "wifi", "enable")
    adb(device, "shell", "input", "keyevent", "82")
    for option in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        adb(device, "shell", "settings", "put", "global", option, "0")
    prefs = b"""<?xml version="1.0" encoding="utf-8"?>
<map>
 <boolean name="__APP_STATE_onboarding_complete" value="true"/>
 <boolean name="__APP_STATE_donation_campaign_shown" value="true"/>
</map>
"""
    if device == RECEIVER:
        prefs = prefs.replace(b"</map>", b' <string name="grimorio_update_channel">Stable</string>\n</map>')
    adb(device, "shell", "-T", f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/{PACKAGE}_preferences.xml'", data=prefs)



apk = Path("app/build/outputs/apk/debug/app-x86_64-debug.apk")
test, = Path("app/build/outputs/apk/androidTest/debug").glob("*.apk")
install(RECEIVER, apk, 720)
adb(RECEIVER, "install", "-g", str(test))
output = adb(RECEIVER, "shell", "am", "instrument", "-w", "-e", "class",
             "eu.kanade.tachiyomi.ui.transfer.TransferLibraryFixtureTest",
             PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner")
(DEST / "instrumentation.txt").write_bytes(output)
assert b"OK (1 test)" in output, output.decode()
adb(RECEIVER, "shell", "cmd", "uimode", "night", "yes")
start_app(RECEIVER)
tap(RECEIVER, "Wi-Fi transfer", "transfer-home")
tap(RECEIVER, "From the library", "open-library")
wait_node(RECEIVER, "Atlas of Tides", "library-phone-atlas")
wait_node(RECEIVER, "Nina Vale", "library-phone-author")
wait_node(RECEIVER, "Garden at Dusk", "library-phone-fallback")
capture(RECEIVER, "library-phone-dark")
tap(RECEIVER, "Atlas of Tides", "select-atlas")
wait_node(RECEIVER, "Review selection (1)", "selection-count")
tap(RECEIVER, "Search the library", "focus-search")
adb(RECEIVER, "shell", "input", "text", "Atlas")
wait_node(RECEIVER, "Clear search", "filtered-search")
assert all(node.attrib.get("text") != "Garden at Dusk" for node in hierarchy(RECEIVER, "search-results"))
adb(RECEIVER, "shell", "input", "keyevent", "4")
tap(RECEIVER, "Clear search", "clear-search")
wait_node(RECEIVER, "Garden at Dusk", "restored-search")
wait_node(RECEIVER, "Review selection (1)", "selection-preserved")
adb(RECEIVER, "shell", "wm", "size", "1200x1600")
adb(RECEIVER, "shell", "settings", "put", "system", "font_scale", "1.3")
adb(RECEIVER, "shell", "cmd", "uimode", "night", "no")
wait_node(RECEIVER, "Review selection (1)", "library-tablet-selection")
wait_node(RECEIVER, "Celestial Map of the Cities Between the Stars", "library-tablet-long-title")
capture(RECEIVER, "library-tablet-light-large-type")
(DEST / "result.txt").write_text("Library picker displayed favorites with covers, supported search, and retained selection.\n")
