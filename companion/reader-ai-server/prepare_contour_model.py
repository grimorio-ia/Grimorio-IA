"""Fetch the pinned ONNX weights used for optional speech balloon cutouts."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from prepare_bubble_model import download


MODELS = {
    "mobile": (
        "moonbox-dev/MobileSAM-ONNX",
        "b9c04f7aa9855152521728def8ac956f8746ed03/fp16",
        {
            "encoder.onnx": (14073062, "69e5ab89f4aa8b10350e147dc33f3b280b6dcac1c9791cf315b818ecf2c984a3"),
            "decoder.onnx": (16497093, "6d0602745ee8f93e8c57d9f660d824fbfec1cfd600b9ee8a060638e076feb266"),
        },
        "MobileSAM / Chaoning Zhang et al.; ONNX export by Moonbox",
    ),
    "companion": (
        "onnx-community/sam2.1-hiera-tiny-ONNX",
        "814a066640debee5a91e70aa401fb8e17e030503/onnx",
        {
            "vision_encoder.onnx": (354238, "4f30aacd3aaefbca81a0b7fe4c1fc96345570ea0a6f80ced599493d1b3be2e8c"),
            "vision_encoder.onnx_data": (134084864, "e83df9866a5afe68ea7f0f721f18f65137fc3acbf0da1c74e946d363e09c69cc"),
            "prompt_encoder_mask_decoder.onnx": (213114, "874414704c5d686db7d206a35f6e15d26563d50c8c4468fccc6739bd7e491dcf"),
            "prompt_encoder_mask_decoder.onnx_data": (20958208, "e9874d900dd4134ed60eab1e97910327c2419e0b2954485d8fd6e7f1a1470f47"),
        },
        "SAM 2.1 Tiny / Meta Platforms, Inc. and affiliates; ONNX export by ONNX Community",
    ),
}


def prepare(mode: str, output: Path) -> None:
    from prepare_bubble_model import model_hash

    repository, revision, files, attribution = MODELS[mode]
    output.mkdir(parents=True, exist_ok=True)
    for name, (size, digest) in files.items():
        path = output / name
        if not path.is_file() or path.stat().st_size != size or model_hash(path) != digest:
            download(
                output, name, size, digest,
                base_url=f"https://huggingface.co/{repository}/resolve/{revision}",
                sha256=True,
            )
    license_text = Path(__file__).resolve().parent.parent.parent / "LICENSE"
    (output / "LICENSE").write_bytes(license_text.read_bytes())
    (output / "NOTICE").write_text(
        f"{attribution}\nhttps://huggingface.co/{repository}\n"
        "Licensed under the Apache License, Version 2.0. Weights were converted to ONNX by the providers above.\n",
        encoding="utf-8",
    )
    (output / "BUILD_INFO.json").write_text(
        json.dumps({"checkpoint": f"{repository}/{revision}", "sha256": {name: value[1] for name, value in files.items()}}),
        encoding="utf-8",
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=MODELS)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    prepare(args.mode, args.output)
