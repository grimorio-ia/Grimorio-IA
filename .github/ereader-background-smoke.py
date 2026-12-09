import os
import re
import subprocess
import time
import struct
import zlib
import xml.etree.ElementTree as ET
from zipfile import ZipFile, BadZipFile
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


from PIL import Image, ImageDraw

TEST = "Grimorio-Image-Format-QA"
PARENT = "/sdcard/Documents/GrimorioQA"
fixture = Path("build") / f"{TEST}.cbz"
png_path = Path("build/source.png")
jpg_path = Path("build/source.jpg")
border = Image.new("RGB", (240, 360), "white")
ImageDraw.Draw(border).rectangle((40, 60, 199, 299), fill=(60, 40, 150))
border.save(png_path)
plain = Image.new("RGB", (243, 357), (25, 140, 80))
plain.save(jpg_path, quality=91)
with ZipFile(fixture, "w") as cbz:
    cbz.write(png_path, "01.png")
    cbz.write(jpg_path, "02.jpg")

def click_button(label, evidence):
    node = wait(label, evidence, scroll=True)
    if int(re.findall(r"\d+", node.attrib["bounds"])[3]) >= 1550:
        adb("shell", "input", "swipe", "550", "1420", "550", "1060", "350")
        node = wait(label, evidence, scroll=True)
    press(node)

def pull_epub(directory, label):
    end = time.monotonic() + 80
    while time.monotonic() < end:
        found = adb("shell", "find", directory, "-name", "*.epub", check=False).decode().splitlines()
        if len(found) == 1:
            local = Path("build") / (label + ".epub")
            adb("pull", found[0], str(local))
            try:
                with ZipFile(local) as z:
                    if z.testzip() is None:
                        return local
            except (OSError, ValueError, BadZipFile):
                pass
        time.sleep(0.5)
    raise AssertionError(f"Could not find a complete EPUB for {label}")

def verify(book, extensions, sizes):
    with ZipFile(book) as z:
        assert z.testzip() is None
        opf = z.read("OEBPS/package.opf").decode()
        manifest = ET.fromstring(opf)
        assert len(manifest.findall(".//{*}itemref")) == len(extensions)
        members = sorted(n for n in z.namelist() if n.startswith("OEBPS/images/"))
        assert len(members) == len(extensions)
        for idx, (member, ext, size) in enumerate(zip(members, extensions, sizes), 1):
            assert member.endswith(f"p{idx:05d}.{ext}"), member
            assert f"images/p{idx:05d}.{ext}" in opf
            assert f"../images/p{idx:05d}.{ext}" in z.read(f"OEBPS/text/p{idx:05d}.xhtml").decode()
            content = z.read(member)
            local = Path("build") / f"probe.{ext}"
            local.write_bytes(content)
            with Image.open(local) as image:
                assert image.format == ("JPEG" if ext == "jpg" else "PNG")
                if size is not None:
                    assert image.size == size, (member, image.size, size)
                else:
                    w, h = image.size
                    assert 160 <= w < 240 and 240 <= h < 360, image.size
        return [z.read(n) for n in members]

def run_picker(target):
    click_button("Generate file", "generate-" + target)
    save = wait("Save", "save-" + target)
    press(save)
    notify("Export saved.")
    return pull_epub(REMOTE, target)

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
    adb("shell", "mkdir", "-p", PARENT)
    adb("push", str(fixture), f"{REMOTE}/{fixture.name}")
    for variant in ("jpg",):
        # Re-enter the normal export screen for each choice, preserving the default test.
        adb("shell", "am", "force-stop", APP)
        adb("shell", "am", "start", "-W", "-n", MAIN)
        tap("More", f"app-home-{variant}")
        tap("Export to e-reader", f"more-{variant}", scroll=True)
        tap("Import files", f"import-{variant}")
        if find(ui(f"picker-{variant}"), [fixture.name]) is None:
            tap(["Show roots", "Open navigation drawer"], f"roots-{variant}")
            tap("Downloads", f"downloads-{variant}")
        tap(fixture.name, f"fixture-{variant}")
        wait("1 of 1 chapters ready", f"ready-{variant}")
        if variant != "jpg":
            if variant == "png":
                tap("PNG", "png-option", scroll=True)
                wait("Lossless encoding. The EPUB may be larger.", "png-selected")
            else:
                wait("Automatic", "automatic-option", scroll=True)
            book = run_picker(variant)
            exts = ["png", "jpg"] if variant == "automatic" else ["png", "png"]
            result = verify(book, exts, [(240, 360), (243, 357)])
            assert result[0] == png_path.read_bytes()
            if variant == "automatic":
                assert result[1] == jpg_path.read_bytes()
            adb("shell", "rm", f"{REMOTE}/{TEST}.epub")
        else:
            tap("One file per chapter", "chapter-layout", scroll=True)
            tap("EPUB 2", "classic-epub", scroll=True)
            tap("JPG", "jpg-option", scroll=True)
            wait("High-quality compression to reduce the EPUB size.", "jpg-selected")
            trim_label = wait("Trim white margins", "trim-margins", scroll=True)
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", trim_label.attrib["bounds"]))
            y = (y1 + y2) // 2
            adb("shell", "input", "tap", str(x1 - 48), str(y))
            toggles = ui("trim-checked")
            active = []
            for n in toggles:
                if n.get("checkable") == "true" and n.get("checked") == "true":
                    left, top, right, bottom = map(int, re.findall(r"\d+", n.get("bounds")))
                    if left < x1 - 48 < right and top < y < bottom:
                        active.append(n)
            assert active, "The crop checkbox did not change to the checked state"
            click_button("Choose folder and export", "choose-folder")
            nodes = ui("tree-picker")
            if find(nodes, ["GrimorioQA"]) is None:
                if find(nodes, ["Documents"]) is None:
                    tap(["Show roots", "Open navigation drawer"], "tree-roots")
                    tap(["Internal storage", "Pixel 5", "sdk_gphone64_x86_64"], "tree-storage")
                tap("Documents", "tree-documents")
            tap("GrimorioQA", "tree-qa")
            tap("Use this folder", "tree-select")
            tap("Allow", "tree-allow")
            notify("Export saved.")
            book = pull_epub(PARENT, variant)
            result = verify(book, ["jpg", "jpg"], [None, (243, 357)])
            assert result[1] == jpg_path.read_bytes()
        screenshot(variant)
        print(f"PASS: {variant} images, dimensions and EPUB content verified", flush=True)
    (DEST / "result.txt").write_text("PASS: EPUB 2 chapter export crops and encodes JPG and preserves unchanged JPG bytes.\n")
except Exception:
    screenshot("failure")
    (DEST / "failure-ui.xml").write_bytes(adb("shell", "uiautomator", "dump", XML, check=False) + adb("exec-out", "cat", XML, check=False))
    (DEST / "files.txt").write_bytes(adb("shell", "find", PARENT, REMOTE, check=False))
    (DEST / "logcat.txt").write_bytes(adb("logcat", "-d", "-t", "8000", check=False))
    raise

