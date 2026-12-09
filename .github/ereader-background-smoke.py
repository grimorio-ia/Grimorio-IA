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
TEST = "Grimorio-Ereader-QA"
PAGES = 140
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

PARENT = "/sdcard/Documents/GrimorioQA"
chapters = {"Opening": 63, "Second": 76}
fixtures = []
for index, (title, pages) in enumerate(chapters.items(), 1):
    fixture = Path("build") / f"QA-{index}.cbz"
    with ZipFile(fixture, "w") as cbz:
        cbz.writestr("ComicInfo.xml", f"<ComicInfo><Series>{TEST}</Series><Title>{title}</Title></ComicInfo>")
        for page in range(pages):
            cbz.writestr(f"{page:04d}.png", png)
    fixtures.append(fixture)

try:
    adb("install", "-g", "app/build/outputs/apk/debug/app-x86_64-debug.apk")
    adb("shell", "wm", "size", "1080x1600")
    adb("shell", "wm", "density", "320")
    for name in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        adb("shell", "settings", "put", "global", name, "0")
    adb("shell", "input", "keyevent", "82")
    adb("shell", "settings", "put", "secure", "long_press_timeout", "350")
    prefs = b'''<?xml version="1.0" encoding="utf-8"?>
<map>
  <boolean name="__APP_STATE_onboarding_complete" value="true"/>
  <boolean name="__APP_STATE_donation_campaign_shown" value="true"/>
  <string name="grimorio_update_channel">Stable</string>
</map>
'''
    adb("shell", "-T", f"run-as {APP} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/{APP}_preferences.xml'", data=prefs)
    adb("shell", "mkdir", "-p", PARENT + "/" + TEST)
    adb("shell", f"echo keep > {PARENT}/{TEST}/sentinel.txt")
    for fixture in fixtures:
        adb("push", str(fixture), f"{REMOTE}/{fixture.name}")
    adb("shell", "am", "start", "-W", "-n", MAIN)
    tap("More", "app-home")
    tap("Export to e-reader", "more", scroll=True)
    tap("Import files", "export-screen")
    if find(ui("system-picker"), [fixtures[0].name]) is None:
        tap(["Show roots", "Open navigation drawer"], "picker-roots")
        tap("Downloads", "picker-downloads")
    first = wait(fixtures[0].name, "picker-files")
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", first.attrib["bounds"]))
    x, y = (x1 + x2) // 2, (y1 + y2) // 2
    for attempt in range(4):
        adb("shell", "input", "swipe", str(x), str(y), str(x), str(y), "1800")
        if find(ui(f"picker-long-press-{attempt}"), ["1 selected"]) is not None:
            break
        time.sleep(0.5)
    else:
        raise AssertionError("Could not select the first file with a long press")
    tap(fixtures[1].name, "picker-second")
    wait("2 selected", "picker-selection-count")
    tap(["Open", "Select"], "picker-open")
    wait("2 of 2 chapters ready", "import-ready")
    tap("One file per chapter", "export-layout", scroll=True)
    tap("Choose folder and export", "export-folder", scroll=True)
    nodes = ui("tree-picker")
    if find(nodes, ["GrimorioQA"]) is None:
        if find(nodes, ["Documents"]) is None:
            tap(["Show roots", "Open navigation drawer"], "tree-roots")
            tap(["Internal storage", "Pixel 5", "sdk_gphone64_x86_64"], "tree-storage")
        tap("Documents", "tree-documents")
    tap("GrimorioQA", "tree-qa")
    tap(["Use this folder", "USE THIS FOLDER"], "tree-select")
    tap(["Allow", "ALLOW"], "tree-allow")
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline:
        activity = adb("shell", "dumpsys", "activity", "activities").decode(errors="replace")
        if any(APP in ln for ln in activity.splitlines() if "mResumedActivity" in ln or "topResumedActivity" in ln):
            break
        time.sleep(0.1)
    else:
        raise AssertionError("The folder picker did not return to the export screen")
    time.sleep(0.4)
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    notify("Export saved.")
    screenshot("saved-in-background")
    assert adb("shell", "cat", f"{PARENT}/{TEST}/sentinel.txt").strip() == b"keep"
    probe = adb("shell", "find", PARENT, "-name", "*.epub").decode().splitlines()
    assert len(probe) == 2, probe
    expected = [f"{i:02d} - {title}.epub" for i, title in enumerate(chapters, 1)]
    assert sorted(Path(path).name for path in probe) == expected, probe
    parents = {str(Path(path).parent) for path in probe}
    assert len(parents) == 1, parents
    assert next(iter(parents)) != f"{PARENT}/{TEST}", parents
    assert Path(next(iter(parents))).name.startswith(TEST), parents
    for title, remote in zip(chapters, sorted(probe)):
        local = Path("build") / Path(remote).name
        adb("pull", remote, str(local))
        with ZipFile(local) as epub:
            assert epub.testzip() is None
            assert title.encode() in epub.read("OEBPS/package.opf")
            pages = sorted(x for x in epub.namelist() if re.fullmatch(r"OEBPS/images/p\d+\.png", x))
            assert len(pages) == chapters[title], len(pages)
            assert all(epub.read(page) == png for page in pages)
    message = f"PASS: Android 15 exported {len(probe)} verified EPUBs and {sum(chapters.values())} intact pages in background, preserving an existing folder."
    print(message, flush=True)
    (DEST / "result.txt").write_text(message + "\n")
except Exception:
    screenshot("failure")
    (DEST / "failure-ui.xml").write_bytes(adb("shell", "uiautomator", "dump", XML, check=False) + adb("exec-out", "cat", XML, check=False))
    (DEST / "activities.txt").write_bytes(adb("shell", "dumpsys", "activity", "activities"))
    (DEST / "notifications.txt").write_bytes(adb("shell", "dumpsys", "notification", "--noredact"))
    (DEST / "files.txt").write_bytes(adb("shell", "find", PARENT, check=False))
    (DEST / "logcat.txt").write_bytes(adb("logcat", "-d", "-t", "10000", check=False))
    raise

