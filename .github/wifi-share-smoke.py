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
    if device in (SENDER, RECEIVER):
        prefs = prefs.replace(b"</map>", b' <string name="grimorio_update_channel">Stable</string>\n</map>')
    adb(device, "shell", "-T", f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/{PACKAGE}_preferences.xml'", data=prefs)



import hashlib
from concurrent.futures import ThreadPoolExecutor

ROOT = "/sdcard/Documents"
SOURCE = "Leitura-QA"
TARGET = "GrimorioQA"
paths = {
    "capa.jpeg": b"synthetic cover image data",
    "Capitulos/01.epub": b"chapter one\n" * 100_000,
    "Capitulos/Extras/01.epub": b"same name in another folder\n" * 137,
}
apk = Path("app/build/outputs/apk/debug/app-x86_64-debug.apk")

def choose_tree(device, label, stage):
    first = wait_node(device, ("Documents", "Show roots", "Open navigation drawer"), stage + "-root", 30)
    if first.attrib.get("text") != "Documents":
        tap_node(device, first)
        model = adb(device, "shell", "getprop", "ro.product.model").decode().strip()
        tap(device, (model, "Internal storage", "This device"), stage + "-internal")
        first = wait_node(device, "Documents", stage + "-documents")
    tap_node(device, first)
    tap(device, label, stage + "-choice")
    tap(device, "Use this folder", stage + "-use")
    tap(device, "Allow", stage + "-permission")

def setup(device):
    install(device, apk, 1080)
    start_app(device)

secondary = None
secondary_log = (DEST / "secondary-emulator.log").open("w")
try:
    sdk = Path(os.environ["ANDROID_HOME"])
    managers = sorted(sdk.glob("cmdline-tools/*/bin/avdmanager"))
    subprocess.run(
        [str(managers[-1]), "create", "avd", "-n", "grimorio-peer", "-k",
         "system-images;android-34;google_apis;x86_64", "-d", "pixel_5", "-f"],
        input=b"no\n", stdout=secondary_log, stderr=subprocess.STDOUT, check=True, timeout=45,
    )
    secondary = subprocess.Popen(
        [str(sdk / "emulator" / "emulator"), "-avd", "grimorio-peer", "-port", "5556",
         "-no-snapshot", "-no-window", "-noaudio", "-no-boot-anim", "-gpu", "swiftshader_indirect",
         "-cores", "2", "-memory", "2048"],
        stdout=secondary_log, stderr=subprocess.STDOUT,
    )
    deadline = time.monotonic() + 150
    while adb(SENDER, "shell", "getprop", "sys.boot_completed", check=False).strip() != b"1":
        if time.monotonic() > deadline or secondary.poll() is not None:
            raise AssertionError("The second emulator did not finish booting")
        time.sleep(2)
    with ThreadPoolExecutor(max_workers=2) as executor:
        list(executor.map(setup, (RECEIVER, SENDER)))
    addresses = [adb(device, "shell", "ip", "-4", "addr", "show", "wlan0").decode() for device in (RECEIVER, SENDER)]
    (DEST / "addresses.txt").write_text("\n".join(addresses))
    adb(SENDER, "shell", "mkdir", "-p", f"{ROOT}/{SOURCE}/Capitulos/Extras", f"{ROOT}/{SOURCE}/Pasta-vazia")
    for index, (relative, data) in enumerate(paths.items(), 1):
        staged = Path("build") / f"fixture-{index}"
        staged.write_bytes(data)
        adb(SENDER, "push", str(staged), f"{ROOT}/{SOURCE}/{relative}")
    adb(RECEIVER, "shell", "mkdir", "-p", f"{ROOT}/{TARGET}/{SOURCE}")
    adb(RECEIVER, "shell", f"echo sentinel > {ROOT}/{TARGET}/{SOURCE}/keep.txt")

    tap(RECEIVER, "Wi-Fi transfer", "receiver-home")
    tap(RECEIVER, "Make this device visible", "receive-start")
    wait_node(RECEIVER, "Visible and ready to receive", "receive-ready")
    tap(RECEIVER, ("Destination folder", "Choose where to save received files"), "open-folder")
    choose_tree(RECEIVER, TARGET, "destination")
    wait_node(RECEIVER, TARGET, "folder-saved")

    tap(SENDER, "Wi-Fi transfer", "sender-home")
    tap(SENDER, "Send a folder", "sender-folder-picker")
    choose_tree(SENDER, SOURCE, "source")
    wait_node(SENDER, "Choose a receiving device", "folder-offer")
    capture(SENDER, "sender-device-choice")
    model = adb(RECEIVER, "shell", "getprop", "ro.product.model").decode().strip()[:18]
    tap(SENDER, model, "nearby-device", 45)
    tap(SENDER, "The numbers match", "sender-compare", 35)
    wait_node(RECEIVER, "Accept transfer", "receiver-review", 35)
    wait_node(RECEIVER, SOURCE, "receiver-folder")
    capture(RECEIVER, "receiver-review")
    tap(RECEIVER, "Accept transfer", "receiver-accept")
    wait_node(RECEIVER, "Transfer received.", "receiver-complete", 40)
    wait_node(SENDER, "Transfer completed.", "sender-complete", 40)
    parent = f"{ROOT}/{TARGET}"
    actual = set(adb(RECEIVER, "shell", "find", parent).decode().splitlines())
    folder = f"{parent}/{SOURCE} (2)"
    assert folder in actual, actual
    assert f"{folder}/Pasta-vazia" in actual, actual
    assert not any(".part" in item for item in actual), actual
    assert adb(RECEIVER, "exec-out", "cat", f"{parent}/{SOURCE}/keep.txt").strip() == b"sentinel"
    for relative, data in paths.items():
        remote = f"{folder}/{relative}"
        assert remote in actual, actual
        received = adb(RECEIVER, "exec-out", "cat", "'" + remote + "'")
        assert hashlib.sha256(received).digest() == hashlib.sha256(data).digest(), relative
    message = "PASS: folder transferred with three intact files, nested folders, an empty folder and the existing destination preserved."
    print(message, flush=True)
    (DEST / "result.txt").write_text(message + "\n")
finally:
    registered = subprocess.run(["adb", "devices"], capture_output=True, timeout=10).stdout.decode()
    for device in (RECEIVER, SENDER):
        if device + "\tdevice" in registered:
            logs = adb(device, "logcat", "-d", "-t", "16000", check=False)
            (DEST / (device + ".log")).write_bytes(logs)
            capture(device, device + "-last")
    if secondary is not None:
        secondary.terminate()
    secondary_log.close()

