"""Bubble Zoom regression coverage and optional real-model endpoint smoke test."""

from __future__ import annotations

from http.client import HTTPConnection
from io import BytesIO
import base64
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import threading
import unittest
from unittest.mock import patch

from PIL import Image, ImageDraw, ImageFont

from bubble_zoom import BubbleDetector, BubbleImageError, MAX_BODY_BYTES, decode_regions
import reader_ai_companion as companion


def dialogue_page() -> bytes:
    image = Image.new("RGB", (720, 960), "white")
    draw = ImageDraw.Draw(image)
    font = ImageFont.load_default(size=24)
    for x, y in ((22, 28), (371, 28), (22, 494), (371, 494)):
        draw.rectangle((x, y, x + 326, y + 445), outline="black", width=5)
        draw.line((x + 4, y + 352, x + 322, y + 268), fill="#888888", width=6)
        draw.ellipse((x + 169, y + 173, x + 285, y + 303), outline="black", width=8)
        draw.arc((x + 188, y + 218, x + 260, y + 282), 10, 160, fill="black", width=4)
        draw.ellipse((x + 212, y + 211, x + 224, y + 225), fill="black")
        draw.ellipse((x + 243, y + 211, x + 255, y + 225), fill="black")
        draw.line([(x + 215, y + 132), (x + 236, y + 171), (x + 175, y + 151)], fill="black", width=4)
        draw.ellipse((x + 18, y + 26, x + 299, y + 163), fill="white", outline="black", width=4)
        draw.multiline_text((x + 158, y + 93), "WE SHOULD\nLEAVE NOW!", fill="black", font=font, anchor="mm", align="center")
    with BytesIO() as buffer:
        image.save(buffer, format="PNG")
        return buffer.getvalue()


def contour_fixture() -> bytes:
    image = Image.new("RGB", (280, 220), "#405585")
    draw = ImageDraw.Draw(image)
    draw.ellipse((33, 43, 247, 174), fill="white", outline="black", width=3)
    draw.multiline_text((140, 107), "HELLO\nTHERE!", fill="black", font=ImageFont.load_default(size=23),
                        anchor="mm", align="center")
    with BytesIO() as buffer:
        image.save(buffer, format="PNG")
        return buffer.getvalue()


def fetch_contour(port, token, region="0.33,0.34,0.67,0.64"):
    connection = HTTPConnection("127.0.0.1", port, timeout=60)
    try:
        connection.request("POST", "/api/bubble-contour", contour_fixture(), {
            "Content-Type": "image/png", "X-Reader-AI-Token": token, "X-Bubble-Region": region,
        })
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


def contour_mask(body):
    result = json.loads(body)
    if result["version"] != 1 or not result["mask"]:
        raise AssertionError(f"Missing the expected contour: {result}")
    return Image.open(BytesIO(base64.b64decode(result["mask"])))


class BubbleOutputTests(unittest.TestCase):
    def test_decodes_multilabel_regions_and_keeps_text_at_the_edge(self):
        detections = decode_regions(
            [[.04, .3, .2, .1], [.7, .7, .2, .2], [float("nan"), .2, .1, .1]],
            [[9, -8, 3, 9, -5], [0, 4, -9, 2, 0], [0, 3, 3, 0, 0]],
        )
        panel, text = detections
        self.assertEqual((panel["kind"], text["kind"]), ("panel", "text"))
        self.assertEqual(text["box"][0], 0.0)
        self.assertAlmostEqual(text["box"][2], .14)
        self.assertGreater(text["score"], .9)

    def test_low_confidence_text_requires_opt_in(self):
        boxes = [[.30, .60, .13, .08]]
        logits = [[-12, -12, -1.26, -12, -12]]

        self.assertEqual(decode_regions(boxes, logits), [])
        candidate, = decode_regions(boxes, logits, include_candidates=True)
        self.assertEqual(candidate["kind"], "text")
        self.assertAlmostEqual(candidate["score"], .2210, places=4)

    def test_invalid_image_is_reported_before_session_initialization(self):
        with TemporaryDirectory() as directory:
            detector = BubbleDetector(Path(directory) / "missing.onnx")
            with self.assertRaises(BubbleImageError):
                detector.detect(b"not an image")
            self.assertIsNone(detector.session)


class BubbleEndpointTests(unittest.TestCase):
    def setUp(self):
        self.server = companion.ReaderAiServer(
            ("127.0.0.1", 0),
            companion.Config(mode="mock_copy", token="test-token"),
        )
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.thread.join, 3)
        self.addCleanup(self.server.shutdown)

    def request(self, body, *, token="test-token", media="image/png", size=None):
        connection = HTTPConnection("127.0.0.1", self.server.server_port, timeout=30)
        try:
            headers = {"Content-Type": media, "X-Reader-AI-Token": token}
            if size is not None:
                headers["Content-Length"] = str(size)
            connection.request("POST", "/api/bubble-zoom", body=body, headers=headers)
            response = connection.getresponse()
            return response.status, response.read()
        finally:
            connection.close()

    def test_authentication_and_size_are_checked_before_body_reads(self):
        with patch.object(self.server.bubble_detector, "detect") as detect:
            self.assertEqual(self.request(b"", token="", size=MAX_BODY_BYTES + 1)[0], 403)
            self.assertEqual(self.request(b"", size=MAX_BODY_BYTES + 1)[0], 413)
            self.assertEqual(self.request(b"body", media="application/zip")[0], 415)
            detect.assert_not_called()

    def test_rejects_malformed_images_and_reports_missing_model(self):
        self.assertEqual(self.request(b"not a page")[0], 400)
        with TemporaryDirectory() as directory:
            self.server.bubble_detector = BubbleDetector(Path(directory) / "missing.onnx")
            self.assertEqual(self.request(dialogue_page())[0], 503)

    def test_busy_upscale_is_not_interrupted(self):
        self.server._subprocess_slot.acquire()
        try:
            with patch.object(self.server.bubble_detector, "detect") as detect:
                self.assertEqual(self.request(dialogue_page())[0], 503)
                detect.assert_not_called()
        finally:
            self.server._subprocess_slot.release()

    def test_contour_authentication_and_regions(self):
        self.assertEqual(fetch_contour(self.server.server_port, "")[0], 403)
        self.assertEqual(fetch_contour(self.server.server_port, "test-token", "NaN,0,1,1")[0], 400)

    @unittest.skipUnless(os.environ.get("GRIMORIO_CONTOUR_MODEL_DIR"), "contour checkpoint not installed")
    def test_contour_preserves_dialogue_and_drops_background(self):
        status, body = fetch_contour(self.server.server_port, "test-token")
        self.assertEqual(status, 200, body)
        with contour_mask(body) as mask:
            self.assertEqual(mask.size, (192, 192))
            self.assertEqual(mask.getpixel((96, 96)), 255)
            self.assertEqual(mask.getpixel((0, 0)), 0)

    @unittest.skipUnless(os.environ.get("GRIMORIO_BUBBLE_MODEL"), "checkpoint not installed for smoke test")
    def test_trained_model_handles_a_complete_request(self):
        self.server.bubble_detector = BubbleDetector(Path(os.environ["GRIMORIO_BUBBLE_MODEL"]))
        status, body = self.request(dialogue_page())
        self.assertEqual(status, 200, body)
        result = json.loads(body)
        self.assertEqual(result["version"], 1)
        self.assertGreater(len(result["regions"]), 0)
        self.assertEqual({"panel", "text"}, {region["kind"] for region in result["regions"]})
        for region in result["regions"]:
            left, top, right, bottom = region["box"]
            self.assertTrue(0 <= left < right <= 1)
            self.assertTrue(0 <= top < bottom <= 1)
