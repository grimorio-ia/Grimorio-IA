"""Verify the Android GPU backend is installed as executable ARM64 APK code."""

import argparse
from pathlib import Path
import struct
from zipfile import ZipFile

NATIVE_FILES = ("libgrimorio_realsr_exec.so", "libncnn.so")
NATIVE_DIR = Path("app/src/main/jniLibs/arm64-v8a")
ASSET_MODELS = "assets/ai/ncnn/arm64/models-Real-ESRGANv3-anime"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    apk = parser.parse_args().apk
    with ZipFile(apk) as archive:
        for filename in NATIVE_FILES:
            content = archive.read(f"lib/arm64-v8a/{filename}")
            if content != (NATIVE_DIR / filename).read_bytes():
                raise ValueError(f"{filename} does not match the backend shipped by the app")
            if not content.startswith(b"\x7fELF\x02\x01") or struct.unpack_from("<H", content, 18)[0] != 183:
                raise ValueError(f"{filename} is not a little-endian ARM64 ELF")
        for filename in ("x2.bin", "x2.param"):
            if archive.getinfo(f"{ASSET_MODELS}/{filename}").file_size == 0:
                raise ValueError(f"Missing contents of the 2× local model: {filename}")
    print("ARM64 GPU backend and 2× model are packaged in the verified APK.")


if __name__ == "__main__":
    main()
