#!/usr/bin/env python3
"""Verify the Android release carries the validated Bubble Zoom model."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile


def verify(apk: Path) -> None:
    with ZipFile(apk) as archive:
        directory = "assets/bubble_zoom/"
        model = archive.getinfo(directory + "model.tflite")
        if model.compress_type != ZIP_STORED:
            raise ValueError("The TFLite model must be stored uncompressed for the Android runtime")
        with archive.open(model) as source:
            digest = hashlib.file_digest(source, "sha256").hexdigest()
        proof = json.loads(archive.read(directory + "BUILD_INFO.json"))
        if proof["mobile_sha256"] != digest:
            raise ValueError("The APK contains different weights from the checked TFLite export")
        if archive.read(directory + "layout.txt").decode().strip() != proof["tflite_input_layout"]:
            raise ValueError("The APK model layout does not match the checked TFLite export")
        if b"Apache License" not in archive.read(directory + "LICENSE"):
            raise ValueError("Missing the detector license")
        if b"Manga109-s" not in archive.read(directory + "NOTICE"):
            raise ValueError("Missing the training-dataset attribution")
        if "lib/arm64-v8a/libtensorflowlite_gpu_jni.so" not in archive.namelist():
            raise ValueError("Missing the LiteRT GPU accelerator in the ARM64 APK")
        contour = "assets/bubble_contour/"
        manifest = json.loads(archive.read(contour + "BUILD_INFO.json"))
        if set(manifest["sha256"]) != {"encoder.onnx", "decoder.onnx"}:
            raise ValueError("Incomplete MobileSAM model manifest")
        for name, expected in manifest["sha256"].items():
            with archive.open(contour + name) as source:
                if hashlib.file_digest(source, "sha256").hexdigest() != expected:
                    raise ValueError(f"The Android model weights changed: {name}")
        if b"Apache License" not in archive.read(contour + "LICENSE") or b"MobileSAM" not in archive.read(contour + "NOTICE"):
            raise ValueError("Missing the contour model license or attribution")
        if "lib/arm64-v8a/libonnxruntime.so" not in archive.namelist():
            raise ValueError("Missing the Android ONNX Runtime library")
        print(f"Verified Bubble Zoom model, provenance, and Android GPU library ({digest})")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    verify(parser.parse_args().apk)
