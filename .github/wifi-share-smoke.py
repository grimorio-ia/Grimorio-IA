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
    if device == SENDER:
        prefs = prefs.replace(b"</map>", b' <string name="grimorio_update_channel">Stable</string>\n</map>')
    adb(device, "shell", "-T", f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs; cat > shared_prefs/{PACKAGE}_preferences.xml'", data=prefs)


def verify_first_update_channel():
    adb(RECEIVER, "shell", "am", "start", "-W", "-n", MAIN)
    wait_node(RECEIVER, "Update channel", "update-channel-first-open", 55)
    wait_node(RECEIVER, "Stable", "update-channel-stable")
    wait_node(RECEIVER, "You can change this later in More → Settings → About → Update channel.",
              "update-channel-instructions")
    capture(RECEIVER, "update-channel-first-open")
    tap(RECEIVER, "Nightly (testing)", "update-channel-nightly")
    tap(RECEIVER, "Save", "update-channel-save")
    wait_node(RECEIVER, "Wi-Fi transfer", "after-update-channel")
    adb(RECEIVER, "shell", "am", "force-stop", PACKAGE)
    preferences = adb(RECEIVER, "exec-out", "run-as", PACKAGE, "cat",
                      f"shared_prefs/{PACKAGE}_preferences.xml")
    assert b'name="grimorio_update_channel">Nightly</string>' in preferences, "Nightly selection was not saved"
    start_app(RECEIVER)
    assert all(node.attrib.get("text") != "Update channel" for node in hierarchy(RECEIVER, "update-channel-reopen"))
    (DEST / "update-channel-result.txt").write_text("Channel selection, instructions and persistence passed.\n")


apk = Path("app/build/outputs/apk/debug/app-x86_64-debug.apk")
test, = Path("app/build/outputs/apk/androidTest/debug").glob("*.apk")
fixture = DEST / PHOTO
photo = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/op8AAAAASUVORK5CYII=")
fixture.write_bytes(photo)
secondary = None
secondary_log = (DEST / "secondary-emulator.log").open("w")
try:
    sdk = Path(os.environ["ANDROID_HOME"])
    managers = sorted(sdk.glob("cmdline-tools/*/bin/avdmanager"))
    assert managers, "AVD Manager is missing"
    subprocess.run(
        [str(managers[-1]), "create", "avd", "-n", "grimorio-peer", "-k",
         "system-images;android-34;google_apis;x86_64", "-d", "pixel_5", "-f"],
        input=b"no\n", stdout=secondary_log, stderr=subprocess.STDOUT, check=True, timeout=45,
    )
    install(RECEIVER, apk, 720)
    adb(RECEIVER, "install", "-g", str(test))
    output = adb(RECEIVER, "shell", "am", "instrument", "-w", "-e", "class",
                 "eu.kanade.tachiyomi.ui.transfer.TransferAndroidSmokeTest",
                 PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner")
    (DEST / "instrumentation.txt").write_bytes(output)
    adb(RECEIVER, "shell", "cmd", "uimode", "night", "yes")
    verify_first_update_channel()
    tap(RECEIVER, "Wi-Fi transfer", "receiver-home")
    tap(RECEIVER, "Make this device visible", "receive-start")
    wait_node(RECEIVER, "Visible and ready to receive", "receive-ready")
    capture(RECEIVER, "receive-dark-phone")
    adb(RECEIVER, "shell", "wm", "size", "1200x1600")
    wait_node(RECEIVER, "Destination folder", "receive-tablet")
    capture(RECEIVER, "receive-dark-tablet")
    adb(RECEIVER, "shell", "wm", "size", "720x1600")

    adb(RECEIVER, "shell", "mkdir", "-p", "/sdcard/Documents/GrimorioQA")
    tap(RECEIVER, ("Destination folder", "Choose where to save received files"), "open-folder")
    first = wait_node(RECEIVER, ("Documents", "Show roots", "Open navigation drawer"), "folder-root", 28)
    if first.attrib.get("text") != "Documents":
        tap_node(RECEIVER, first)
        model = adb(RECEIVER, "shell", "getprop", "ro.product.model").decode().strip()
        tap(RECEIVER, (model, "Internal storage", "This device"), "folder-internal")
        first = wait_node(RECEIVER, "Documents", "folder-documents")
    tap_node(RECEIVER, first)
    tap(RECEIVER, "GrimorioQA", "folder-choice")
    tap(RECEIVER, "Use this folder", "folder-use")
    tap(RECEIVER, "Allow", "folder-permission")
    wait_node(RECEIVER, "GrimorioQA", "folder-saved")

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
    install(SENDER, apk, 720)
    addresses = [adb(device, "shell", "ip", "-4", "addr", "show", "wlan0").decode() for device in (RECEIVER, SENDER)]
    (DEST / "addresses.txt").write_text("\n".join(addresses))
    adb(SENDER, "push", str(fixture), "/sdcard/Download/" + PHOTO)
    adb(SENDER, "shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
        "-d", "file:///sdcard/Download/" + PHOTO)
    options = adb(SENDER, "shell", "cmd", "package", "query-activities", "--brief",
                  "-a", "android.intent.action.SEND", "-t", "image/png")
    (DEST / "sharesheet-targets.txt").write_bytes(options)
    assert b"ShareToGrimorio" in options, options.decode()
    launch = adb(SENDER, "shell", "cmd", "package", "resolve-activity", "--brief",
                 "-a", "android.intent.action.MAIN", "-c", "android.intent.category.APP_FILES",
                 check=False).decode().strip().splitlines()
    if launch and "documentsui" in launch[-1]:
        files = launch[-1]
    else:
        packages = adb(SENDER, "shell", "pm", "list", "packages").decode()
        authority = "com.google.android.documentsui" if "com.google.android.documentsui" in packages else "com.android.documentsui"
        files = authority + "/com.android.documentsui.files.FilesActivity"
    adb(SENDER, "shell", "am", "start", "-n", files)
    try:
        node = wait_node(SENDER, PHOTO, "files-recent", 8)
    except AssertionError:
        tap(SENDER, ("Show roots", "Open navigation drawer"), "files-roots")
        tap_node(SENDER, wait_node(SENDER, "Downloads", "files-downloads", resource_id="android:id/title"))
        node = wait_node(SENDER, PHOTO, "files-photo")
    tap_node(SENDER, node, hold=True)
    tap(SENDER, ("Share", "Share selected items"), "photo-share")
    capture(SENDER, "sharesheet")
    chooser = wait_node(SENDER, "Sharing image", "sharesheet-headline")
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", chooser.attrib["bounds"]))
    adb(SENDER, "shell", "input", "swipe", "360", str(y1 + 15), "360", "330", "500")
    capture(SENDER, "sharesheet-expanded")
    tap(SENDER, ("Grimório IA", "Grimório IA Dev", "Grimório IA (Dev)"), "system-share", 30)
    wait_node(SENDER, "Choose a receiving device", "share-opens-send")
    capture(SENDER, "devices-light-phone")
    model = adb(RECEIVER, "shell", "getprop", "ro.product.model").decode().strip()[:18]
    tap(SENDER, model, "nearby-device", 35)
    wait_node(SENDER, "The numbers match", "sender-pairing", 20)
    capture(SENDER, "sender-pairing")
    tap(SENDER, "The numbers match", "sender-compare")
    wait_node(RECEIVER, "Accept transfer", "receiver-review", 25)
    wait_node(RECEIVER, PHOTO, "receiver-file")
    capture(RECEIVER, "receiver-review")
    tap(RECEIVER, "Accept transfer", "receiver-accept")
    wait_node(RECEIVER, "Transfer received.", "receiver-complete", 25)
    wait_node(SENDER, "Transfer completed.", "sender-complete", 25)
    received = adb(RECEIVER, "exec-out", "cat", "/sdcard/Documents/GrimorioQA/" + PHOTO)
    assert received == photo, "The received photo bytes were different"
    (DEST / "result.txt").write_text("Photo sent from Android sharesheet and received byte-for-byte.\n")
    assert b"OK (3 tests)" in output, output.decode()
finally:
    registered = subprocess.run(["adb", "devices"], capture_output=True, timeout=10).stdout.decode()
    for device in [RECEIVER, SENDER]:
        if device + "\tdevice" in registered:
            logs = adb(device, "logcat", "-d", "-s", "AndroidRuntime:E", "System.err:W", "Tachiyomi:W", "WifiTransferController:W", check=False)
            (DEST / (device + ".log")).write_bytes(logs)
    if secondary is not None:
        secondary.terminate()
    secondary_log.close()
