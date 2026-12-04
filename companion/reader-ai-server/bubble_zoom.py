"""RF-DETR page analysis shared by the Companion endpoint and its smoke test."""

from __future__ import annotations

from io import BytesIO
from pathlib import Path
from typing import Any

from PIL import Image, UnidentifiedImageError


INPUT_SIZE = 576
MAX_IMAGE_PIXELS = 16_000_000
MAX_BODY_BYTES = 8 * 1024 * 1024
MAX_REGIONS = 120
MEAN = (0.485, 0.456, 0.406)
STD = (0.229, 0.224, 0.225)
TEXT_THRESHOLD = 0.40
CANDIDATE_THRESHOLD = 0.20


class BubbleImageError(ValueError):
    pass


class BubbleUnavailableError(RuntimeError):
    pass


class BubbleDetector:
    def __init__(self, model_path: Path) -> None:
        self.model_path = model_path
        self.session: Any = None
        self.numpy: Any = None

    def _load(self) -> None:
        if self.session is not None:
            return
        if not self.model_path.is_file():
            raise BubbleUnavailableError("The Companion bubble model is missing")
        try:
            import numpy
            import onnxruntime as ort

            options = ort.SessionOptions()
            options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
            options.enable_mem_pattern = False
            options.intra_op_num_threads = 2
            available = ort.get_available_providers()
            gpu = [name for name in ("DmlExecutionProvider", "CUDAExecutionProvider") if name in available]
            session = ort.InferenceSession(
                str(self.model_path),
                sess_options=options,
                providers=[*gpu[:1], "CPUExecutionProvider"],
            )
        except (ImportError, OSError, RuntimeError, ValueError) as exc:
            raise BubbleUnavailableError("The Companion could not initialize RF-DETR") from exc
        self.session = session
        self.numpy = numpy

    def detect(self, body: bytes, *, include_candidates: bool = False) -> dict[str, Any]:
        try:
            with Image.open(BytesIO(body)) as image:
                if image.format not in ("JPEG", "PNG"):
                    raise BubbleImageError("Expected a JPEG or PNG page")
                width, height = image.size
                if width < 1 or height < 1 or width * height > MAX_IMAGE_PIXELS:
                    raise BubbleImageError("Page dimensions exceed the analysis limit")
                resized = image.convert("RGB").resize((INPUT_SIZE, INPUT_SIZE), Image.Resampling.BILINEAR)
        except (UnidentifiedImageError, Image.DecompressionBombError, OSError, SyntaxError) as exc:
            raise BubbleImageError("Unreadable page image") from exc

        self._load()
        np = self.numpy
        pixels = np.asarray(resized, dtype=np.float32) / 255.0
        pixels = (pixels - np.asarray(MEAN, dtype=np.float32)) / np.asarray(STD, dtype=np.float32)
        tensor = np.ascontiguousarray(pixels.transpose(2, 0, 1)[None])
        boxes, logits = self.session.run(["dets", "labels"], {"input": tensor})
        if len(boxes) != 1 or len(logits) != 1 or len(boxes[0]) != len(logits[0]):
            raise BubbleUnavailableError("Unexpected RF-DETR output shape")
        providers = self.session.get_providers()
        return {
            "version": 1,
            "provider": providers[0],
            "regions": decode_regions(boxes[0], logits[0], include_candidates=include_candidates),
        }


def decode_regions(boxes: Any, logits: Any, *, include_candidates: bool = False) -> list[dict[str, Any]]:
    from math import exp, isfinite

    regions = []
    classes = ((1, "panel", 0.45), (2, "text", CANDIDATE_THRESHOLD if include_candidates else TEXT_THRESHOLD))
    for box, scores in zip(boxes, logits):
        if len(box) != 4 or len(scores) <= 2 or not all(isfinite(value) for value in box):
            continue
        center_x, center_y, width, height = (float(value) for value in box)
        left, top, right, bottom = (
            max(0.0, min(1.0, value))
            for value in (
                center_x - width / 2, center_y - height / 2,
                center_x + width / 2, center_y + height / 2,
            )
        )
        if right <= left or bottom <= top:
            continue
        for index, label, minimum in classes:
            logit = float(scores[index])
            if not isfinite(logit):
                continue
            score = 1 / (1 + exp(-max(-60.0, min(60.0, logit))))
            if score >= minimum:
                regions.append({
                    "kind": label,
                    "score": score,
                    "box": [left, top, right, bottom],
                })
    regions.sort(key=lambda region: region["score"], reverse=True)
    return regions[:MAX_REGIONS]
