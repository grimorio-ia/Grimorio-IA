#!/usr/bin/env python3
"""Convert the pinned Companion weights into the Android Bubble Zoom asset and verify parity."""

from __future__ import annotations

import argparse
import faulthandler
from io import BytesIO
import json
from pathlib import Path
import shutil
from tempfile import TemporaryDirectory

from prepare_bubble_model import MODEL_NAME, MODEL_SHA256, REVISION, model_hash, prepare


def convert(output: Path) -> None:
    # TensorFlow must be imported before ONNX (both use Abseil in their native runtime).
    import tensorflow as tf
    import numpy as np
    from PIL import Image
    from rfdetr.export._tflite.exporter import TFLiteConfig, TFLiteExporter

    from bubble_zoom import INPUT_SIZE, MEAN, STD, decode_regions
    from test_bubble_zoom import dialogue_page

    tf.config.threading.set_intra_op_parallelism_threads(2)
    tf.config.threading.set_inter_op_parallelism_threads(2)
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix="grimorio-bubble-") as staging:
        stage = Path(staging)
        print('Verifying the source checkpoint and attribution')
        prepare(stage)
        print('Exporting RF-DETR to TFLite FP16')
        exporter = TFLiteExporter(TFLiteConfig(output_dir=stage / "export", quantization="fp16"))
        fp16 = exporter.convert_onnx(stage / MODEL_NAME)
        if not fp16.name.endswith("_fp16.tflite"):
            raise ValueError(f"Expected the FP16 artifact, got {fp16.name}")

        with Image.open(BytesIO(dialogue_page())) as image:
            pixels = np.asarray(
                image.convert("RGB").resize((INPUT_SIZE, INPUT_SIZE), Image.Resampling.BILINEAR),
                dtype=np.float32,
            )
        nhwc = ((pixels / 255 - np.asarray(MEAN, np.float32)) / np.asarray(STD, np.float32))[None]
        nchw = np.ascontiguousarray(nhwc.transpose(0, 3, 1, 2))

        print('Comparing TFLite and ONNX detections')
        import onnxruntime as ort

        options = ort.SessionOptions()
        options.intra_op_num_threads = 2
        reference = ort.InferenceSession(str(stage / MODEL_NAME), sess_options=options, providers=["CPUExecutionProvider"])
        expected_boxes, expected_logits = reference.run(["dets", "labels"], {"input": nchw})

        interpreter = tf.lite.Interpreter(model_path=str(fp16), num_threads=2)
        interpreter.allocate_tensors()
        inputs = interpreter.get_input_details()
        if len(inputs) != 1 or inputs[0]["dtype"] != np.float32:
            raise ValueError("Unexpected TFLite model input")
        shape = tuple(inputs[0]["shape"])
        if shape == tuple(nhwc.shape):
            layout, image_tensor = "NHWC", nhwc
        elif shape == tuple(nchw.shape):
            layout, image_tensor = "NCHW", nchw
        else:
            raise ValueError(f"Unexpected TFLite input shape: {shape}")
        interpreter.set_tensor(inputs[0]["index"], image_tensor)
        interpreter.invoke()

        outputs = {
            tuple(item["shape"]): interpreter.get_tensor(item["index"])
            for item in interpreter.get_output_details()
        }
        if set(outputs) != {(1, 300, 4), (1, 300, 5)}:
            raise ValueError(f"Unexpected TFLite output shapes: {set(outputs)}")
        actual_boxes, actual_logits = outputs[(1, 300, 4)], outputs[(1, 300, 5)]
        if not np.isfinite(actual_boxes).all() or not np.isfinite(actual_logits).all():
            raise ValueError("TFLite output contains non-finite scores or coordinates")
        baseline = decode_regions(expected_boxes[0], expected_logits[0])
        converted = decode_regions(actual_boxes[0], actual_logits[0])
        verify_regions(baseline, converted)
        summary = {
            "upstream_revision": REVISION,
            "upstream_sha256": MODEL_SHA256,
            "mobile_sha256": model_hash(fp16),
            "comparison": "ONNX CPU and TFLite CPU on a synthetic dialogue page",
            "tflite_input_layout": layout,
            "baseline_regions": len(baseline),
            "converted_regions": len(converted),
        }

        shutil.copyfile(fp16, output / "model.tflite")
        shutil.copyfile(stage / "LICENSE", output / "LICENSE")
        shutil.copyfile(stage / "NOTICE", output / "NOTICE")
        (output / "layout.txt").write_text(f"{layout}\n", encoding="utf-8")
        (output / "BUILD_INFO.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(summary))


def verify_regions(baseline: list, converted: list) -> None:
    def overlap(a: list, b: list) -> float:
        left, top, right, bottom = a
        other_left, other_top, other_right, other_bottom = b
        intersection = max(0, min(right, other_right) - max(left, other_left)) * max(
            0, min(bottom, other_bottom) - max(top, other_top),
        )
        union = (right - left) * (bottom - top) + (
            other_right - other_left
        ) * (other_bottom - other_top) - intersection
        return intersection / union

    trusted = [item for item in baseline if item["score"] >= .60]
    if {"panel", "text"} - {item["kind"] for item in trusted}:
        raise ValueError("The reference fixture must contain both panels and dialogue")
    for item in trusted:
        matched = any(
            other["kind"] == item["kind"] and overlap(item["box"], other["box"]) >= .80
            for other in converted
        )
        if not matched:
            raise ValueError(f"TFLite lost a confident ONNX region: {item}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    faulthandler.dump_traceback_later(180, repeat=True)
    try:
        convert(parser.parse_args().output)
    finally:
        faulthandler.cancel_dump_traceback_later()
