"""Verify the Android GPU backend is installed as executable ARM64 APK code."""

import argparse
from hashlib import sha256
from pathlib import Path
import struct
from zipfile import ZipFile

NATIVE_FILES = {
    "libgrimorio_realsr_exec.so": "d74e2ff5366a3b548118d78d72a4e8e197c764dfda4222a1718c10f50cdece2b",
    "libncnn.so": "87d150e735157b09aa20f26f5e57f72468c548e7ce98ce407ec50ee7e14a52dd",
}
NATIVE_DIR = Path("app/src/main/jniLibs/arm64-v8a")
ASSET_MODELS = "assets/ai/ncnn/arm64"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    apk = parser.parse_args().apk
    with ZipFile(apk) as archive:
        for filename, expected_hash in NATIVE_FILES.items():
            content = archive.read(f"lib/arm64-v8a/{filename}")
            if sha256(content).hexdigest() != expected_hash:
                raise ValueError(f"{filename} differs from the original Grimório runtime")
            if content != (NATIVE_DIR / filename).read_bytes():
                raise ValueError(f"{filename} does not match the backend shipped by the app")
            if not content.startswith(b"\x7fELF\x02\x01") or struct.unpack_from("<H", content, 18)[0] != 183:
                raise ValueError(f"{filename} is not a little-endian ARM64 ELF")
        for scale, directory in ((2, "models-Real-ESRGANv3-anime"), (4, "models-Real-ESRGAN-anime")):
            for extension in ("bin", "param"):
                filename = f"{ASSET_MODELS}/{directory}/x{scale}.{extension}"
                if archive.getinfo(filename).file_size == 0:
                    raise ValueError(f"Missing contents of the {scale}× local model: {filename}")
    print("ARM64 GPU backend and 2× and 4× models are packaged in the verified APK.")


if __name__ == "__main__":
    main()
