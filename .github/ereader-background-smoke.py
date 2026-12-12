import os
import re
import subprocess
import time
import struct
import zlib
import xml.etree.ElementTree as ET
from zipfile import ZipFile
from pathlib import Path

APP = "app.mihon.remote.dev"
MAIN = APP + "/eu.kanade.tachiyomi.ui.main.MainActivity"
DEST = Path("build/ereader-background-evidence")
DEST.mkdir(parents=True, exist_ok=True)
TEST = "Grimorio-Recover-QA"
PAGES = 48
REMOTE = "/sdcard/Download"
XML = "/data/local/tmp/ereader-bg-qa.xml"

def adb(*args, data=None, check=True):
    return subprocess.run(["adb", *args], input=data, capture_output=True, check=check, timeout=90).stdout

def ui(label):
    adb("shell", "uiautomator", "dump", XML, check=False)
    raw = adb("exec-out", "cat", XML, check=False)
    (DEST / (label + ".xml")).write_bytes(raw)
    try:
        return list(ET.fromstring(raw).iter("node"))
    except ET.ParseError:
        return []

def find(nodes, labels):
    labels = {label.lower() for label in labels}
    for node in nodes:
        if node.attrib.get("enabled") != "true":
            continue
        if any(node.attrib.get(key, "").lower() in labels for key in ("text", "content-desc")):
            return node

def wait(labels, label, scroll=False):
    if isinstance(labels, str):
        labels = [labels]
    until = time.monotonic() + 55
    while time.monotonic() < until:
        nodes = ui(label)
        launcher = find(nodes, ["Pixel Launcher isn't responding"])
        system = find(nodes, ["System UI isn't responding"])
        if launcher is not None or system is not None:
            dismiss = find(nodes, ["Close app" if launcher is not None else "Wait"])
            if dismiss is not None:
                press(dismiss)
                if label == "app-home":
                    adb("shell", "am", "start", "-W", "-n", MAIN)
                time.sleep(0.5)
                continue
        node = find(nodes, labels)
        if node is not None:
            return node
        if scroll:
            adb("shell", "input", "swipe", "530", "1300", "530", "480", "410")
        else:
            time.sleep(0.4)
    raise AssertionError(f"Missing {labels}, see {label}.xml")

def press(node, home=False):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    x, y = (x1+x2)//2, (y1+y2)//2
    command = f"input tap {x} {y}"
    if home:
        command += "; input keyevent KEYCODE_HOME"
    adb("shell", command)

def tap(labels, phase, scroll=False):
    press(wait(labels, phase, scroll))

def notify(text, seconds=90):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        notification = adb("shell", "dumpsys", "notification", "--noredact").decode(errors="replace")
        if text in notification:
            return
        time.sleep(0.8)
    raise AssertionError(f"Missing notification: {text}")

def screenshot(name):
    (DEST / (name + ".png")).write_bytes(adb("exec-out", "screencap", "-p", check=False))

def chunk(tag, value):
    return struct.pack(">I", len(value)) + tag + value + struct.pack(">I", zlib.crc32(tag + value))

size = 512
pixels = b"".join(b"\0" + os.urandom(size*3) for _ in range(size))
png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">2I5B",size,size,8,2,0,0,0)) +
       chunk(b"IDAT", zlib.compress(pixels, 1)) + chunk(b"IEND", b""))
fixture = Path("build") / (TEST + ".cbz")
with ZipFile(fixture, "w") as cbz:
    for page in range(PAGES):
        cbz.writestr(f"{page:04d}.png", png)

try:
    adb("install", "-g", "app/build/outputs/apk/debug/app-x86_64-debug.apk")
    adb("shell", "wm", "size", "1080x1600")
    adb("shell", "wm", "density", "320")
    for name in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        adb("shell", "settings", "put", "global", name, "0")
    adb("shell", "input", "keyevent", "82")
    prefs = b'''<?xml version="1.0" encoding="utf-8"?>
<map>
  <boolean name="__APP_STATE_onboarding_complete" value="true"/>
  <boolean name="__APP_STATE_donation_campaign_shown" value="true"/>
  <string name="grimorio_update_channel">Stable</string>
</map>
'''
    adb("shell", "-T", f"run-as {APP} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/{APP}_preferences.xml'", data=prefs)
    adb("push", str(fixture), f"{REMOTE}/{fixture.name}")
    adb("shell", "am", "start", "-W", "-n", MAIN)
    tap("More", "app-home")
    tap("Export to e-reader", "more", scroll=True)
    tap("Import files", "export-screen")
    if find(ui("system-picker"), [fixture.name]) is None:
        tap(["Show roots", "Open navigation drawer"], "picker-roots")
        tap("Downloads", "picker-downloads")
    tap(fixture.name, "picker-file")
    crop = wait("Trim white margins", "crop", scroll=True)
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", crop.attrib["bounds"]))
    adb("shell", "input", "tap", str(x1 - 48), str((y1 + y2) // 2))
    nodes = ui("export-default-controls")
    assert find(nodes, ["Export in the background"]) is None, "Deprecated export checkbox still visible"
    press(wait("Generate file", "generate-button", scroll=True), home=True)
    notify("Export ready")
    screenshot("home-while-export-ready")
    # Restart the app process after generation, exercising recovery of the verified temporary book.
    previous = adb("shell", "pidof", APP, check=False).strip()
    adb("shell", "am", "kill", APP)
    time.sleep(2)
    assert not adb("shell", "pidof", APP, check=False).strip(), ("Export service did not release the process", previous)
    files = adb("shell", "run-as", APP, "find", "files/pending-reader-exports", "-name", "*.epub")
    assert files.decode().strip().endswith(TEST + ".epub"), files
    adb("shell", "run-as", APP, "rm", "-rf", "cache/reader-exports")
    assert adb("shell", "run-as", APP, "test", "-s", files.decode().strip()) == b""
    adb("shell", "cmd", "statusbar", "expand-notifications")
    tap("Choose where to save", "ready-notification")
    until = time.monotonic() + 45
    while time.monotonic() < until:
        nodes = ui("save-picker")
        picker = find(nodes, ["Save"])
        if picker is not None:
            break
        reopened = find(nodes, ["Choose where to save"])
        if reopened is not None and reopened.attrib.get("package") == APP:
            press(reopened)
        time.sleep(0.4)
    else:
        raise AssertionError("Could not open Android's save picker from the recovered export")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    wait("Files ready to save", "recover-after-cancel")
    adb("shell", "am", "force-stop", APP)
    adb("shell", "am", "start", "-W", "-n", MAIN)
    nodes = ui("restart-without-notification")
    if find(nodes, ["Files ready to save"]) is None:
        tap("More", "recover-main-menu")
        tap("Export to e-reader", "recover-export-again", scroll=True)
    tap("Files ready to save", "recover-persistent-button")
    tap("Choose where to save", "recover-saved-export")
    tap("Save", "recover-final-picker")
    # Press Home after Android has returned the destination to the app, like a user leaving mid-export.
    until = time.monotonic() + 45
    while time.monotonic() < until:
        activity = adb("shell", "dumpsys", "activity", "activities").decode(errors="replace")
        if any(APP in ln for ln in activity.splitlines() if "mResumedActivity" in ln or "topResumedActivity" in ln):
            break
        time.sleep(0.1)
    else:
        raise AssertionError("The Android save picker did not return after Save")
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    notify("Export saved.", seconds=35)
    probe = adb("shell", "find", REMOTE, "-maxdepth", "1", "-name", "*.epub").decode().splitlines()
    if not probe:
        probe = adb("shell", "find", "/sdcard/Documents", "-maxdepth", "1", "-name", "*.epub", check=False).decode().splitlines()
    assert len(probe) == 1, probe
    archive = Path("build") / "saved.epub"
    adb("pull", probe[0], str(archive))
    with ZipFile(archive) as epub:
        assert epub.testzip() is None
        pages = sorted(x for x in epub.namelist() if re.fullmatch(r"OEBPS/images/p\d+\.png", x))
        assert len(pages) == PAGES, len(pages)
        assert epub.read(pages[0]) == png and epub.read(pages[-1]) == png
    leftover = adb("shell", "run-as", APP, "find", "files/pending-reader-exports", "-name", "*.epub")
    assert not leftover.strip(), leftover
    print(f"PASS: recovered {PAGES} intact pages after process death, cache cleanup, cancelling the picker and reopening export", flush=True)
    (DEST / "result.txt").write_text(f"PASS: background export, restart, picker and verified copy ({PAGES} pages)\n")
except Exception:
    screenshot("failure")
    (DEST / "failure-ui.xml").write_bytes(adb("shell", "uiautomator", "dump", XML, check=False) + adb("exec-out", "cat", XML, check=False))
    (DEST / "activities.txt").write_bytes(adb("shell", "dumpsys", "activity", "activities"))
    (DEST / "notifications.txt").write_bytes(adb("shell", "dumpsys", "notification", "--noredact"))
    (DEST / "downloads.txt").write_bytes(adb("shell", "ls", "-l", "/sdcard/Download", check=False))
    (DEST / "logcat.txt").write_bytes(adb("logcat", "-d", "-t", "15000", check=False))
    raise
