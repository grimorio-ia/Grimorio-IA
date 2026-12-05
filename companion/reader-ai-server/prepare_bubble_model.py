#!/usr/bin/env python3
"""Fetch the exact RF-DETR model and license files used by the Companion."""

from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import tempfile
from urllib.request import urlopen


MODEL_NAME = "manga-panel-rfdetr-med-576.onnx"
REVISION = "4affe8220ac7869e8b0ae9469364147ab9e7d7a5"
MODEL_SIZE = 120_592_688
MODEL_SHA256 = "38d42cd9717359914aa40376ec554c7741e4abf37c989ce8a16e6c7c9bc37a29"
BASE_URL = f"https://huggingface.co/forkger/manga-panel-rfdetr/resolve/{REVISION}"
NOTICES = {
    "LICENSE": (11_358, "d645695673349e3947e8e5ae42332d0ac3164cd7"),
    "NOTICE": (428, "7b8135c276eb5942ba5117a98a83a17be734d918"),
}


def prepare(directory: Path) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    model = directory / MODEL_NAME
    if not model.is_file() or model.stat().st_size != MODEL_SIZE or model_hash(model) != MODEL_SHA256:
        download(directory, MODEL_NAME, MODEL_SIZE, MODEL_SHA256)
    for name, (size, digest) in NOTICES.items():
        destination = directory / name
        if not destination.is_file() or destination.stat().st_size != size or blob_hash(destination) != digest:
            download(directory, name, size, digest)


def model_hash(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def blob_hash(path: Path) -> str:
    data = path.read_bytes()
    return hashlib.sha1(f"blob {len(data)}\0".encode() + data).hexdigest()


def download(
    directory: Path, name: str, size: int, digest: str, *, base_url: str = BASE_URL, sha256: bool | None = None,
) -> None:
    with tempfile.TemporaryDirectory(dir=directory) as staging:
        temporary = Path(staging) / name
        with urlopen(f"{base_url}/{name}", timeout=120) as source, temporary.open("wb") as target:
            remaining = size
            while remaining:
                chunk = source.read(min(1024 * 1024, remaining))
                if not chunk:
                    raise ValueError(f"Incomplete download for {name}")
                target.write(chunk)
                remaining -= len(chunk)
            if source.read(1):
                raise ValueError(f"Unexpected size for {name}")
        if sha256 is None:
            sha256 = name == MODEL_NAME
        actual = model_hash(temporary) if sha256 else blob_hash(temporary)
        if actual != digest:
            raise ValueError(f"Checksum mismatch for {name}")
        temporary.replace(directory / name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    prepare(parser.parse_args().directory)
