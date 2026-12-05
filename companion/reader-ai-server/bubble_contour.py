"""SAM 2.1 cutout inference for a detected speech balloon."""

from __future__ import annotations

import base64
from io import BytesIO
from pathlib import Path

from PIL import Image, UnidentifiedImageError

from bubble_zoom import BubbleImageError, BubbleUnavailableError


SIZE = 1024
MASK_SIZE = 192
MAX_EDGE = 768


class BubbleContourDetector:
    def __init__(self, directory: Path):
        self.directory = directory
        self.sessions = None

    def _load(self):
        if self.sessions is not None:
            return self.sessions
        import onnxruntime as ort

        options = ort.SessionOptions()
        options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        options.enable_mem_pattern = False
        options.intra_op_num_threads = 2
        names = ("vision_encoder.onnx", "prompt_encoder_mask_decoder.onnx")
        if not all((self.directory / name).is_file() for name in names):
            raise BubbleUnavailableError("The Companion contour model is missing")
        available = ort.get_available_providers()
        gpu = next((p for p in ("DmlExecutionProvider", "CUDAExecutionProvider") if p in available), None)
        providers = [gpu, "CPUExecutionProvider"] if gpu else ["CPUExecutionProvider"]
        self.sessions = tuple(
            ort.InferenceSession(str(self.directory / name), sess_options=options, providers=providers) for name in names
        )
        return self.sessions

    def detect(self, body: bytes, box: tuple[float, ...]) -> dict:
        import numpy as np

        if len(box) != 4 or not (0 <= box[0] < box[2] <= 1 and 0 <= box[1] < box[3] <= 1):
            raise BubbleImageError("Invalid contour text region")
        try:
            with Image.open(BytesIO(body)) as image:
                if image.format not in ("JPEG", "PNG") or not (1 <= max(image.size) <= MAX_EDGE):
                    raise BubbleImageError("Invalid contour image")
                rgb = image.convert("RGB").resize((SIZE, SIZE), Image.Resampling.BILINEAR)
        except (UnidentifiedImageError, OSError, SyntaxError, Image.DecompressionBombError) as error:
            raise BubbleImageError("Unreadable contour image") from error

        encoder, decoder = self._load()
        pixels = np.asarray(rgb, dtype=np.float32)
        pixels = (pixels - np.array([123.675, 116.28, 103.53], np.float32)) / np.array(
            [58.395, 57.12, 57.375], np.float32,
        )
        embeddings = encoder.run(None, {"pixel_values": np.ascontiguousarray(pixels.transpose(2, 0, 1)[None])})
        left, top, right, bottom = box
        center = ((left + right) / 2, (top + bottom) / 2)
        horizontal, vertical = (right - left) * .55, (bottom - top) * .65
        prompt = (max(0., left-horizontal), max(0., top-vertical), min(1., right+horizontal), min(1., bottom+vertical))
        scores, masks, _ = decoder.run(None, {
            "input_points": np.array([[ [center] ]], np.float32) * SIZE,
            "input_labels": np.ones((1, 1, 1), dtype=np.int64),
            "input_boxes": np.array([[prompt]], np.float32) * SIZE,
            **{f"image_embeddings.{index}": value for index, value in enumerate(embeddings)},
        })
        box_pixels = (int(left*MASK_SIZE), int(top*MASK_SIZE), int(np.ceil(right*MASK_SIZE)), int(np.ceil(bottom*MASK_SIZE)))
        x, y, x2, y2 = box_pixels
        for index in np.argsort(scores[0, 0])[::-1]:
            if not np.isfinite(scores[0, 0, index]) or scores[0, 0, index] < .65:
                continue
            image = Image.fromarray(masks[0, 0, index]).resize((MASK_SIZE, MASK_SIZE), Image.Resampling.BILINEAR)
            included = np.asarray(image) > 0
            if included[y:y2, x:x2].mean() < .88 or not (.04 <= included.mean() <= .82):
                continue
            with BytesIO() as output:
                Image.fromarray(np.uint8(included) * 255).save(output, format="PNG")
                return {"version": 1, "mask": base64.b64encode(output.getvalue()).decode("ascii")}
        return {"version": 1, "mask": None}
