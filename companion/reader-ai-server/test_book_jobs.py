import errno
import hashlib
import json
import os
import secrets
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
import zipfile
from http.client import HTTPConnection
from io import BytesIO
from pathlib import Path

from PIL import Image, ImageDraw

from book_jobs import _validate_manifest
from reader_ai_companion import Config, ReaderAiServer


def sample_jpg():
    result = BytesIO()
    image = Image.new("RGB", (160, 200), "white")
    ImageDraw.Draw(image).rectangle((15, 15, 144, 184), fill="black")
    image.save(result, "JPEG", quality=98)
    return result.getvalue()


class BookJobsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        with patch.dict(os.environ, {"LOCALAPPDATA": self.directory.name}):
            self.server = ReaderAiServer(("127.0.0.1", 0), Config(mode="mock_copy", token="book-test"))
        self.server.book_jobs.root = Path(self.directory.name) / "jobs"
        self.addCleanup(self.server.server_close)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.server.shutdown)
        self.token = secrets.token_hex(32)

    def request(self, method, path, body=None, key=None, authorized=True):
        headers = {"X-Reader-AI-Book-Key": key or self.token}
        if authorized:
            headers["X-Reader-AI-Token"] = "book-test"
        connection = HTTPConnection("127.0.0.1", self.server.server_port, timeout=30)
        try:
            connection.request(method, path, body, headers)
            reply = connection.getresponse()
            return reply.status, reply.read()
        finally:
            connection.close()

    def export_manifest(self, image_format="PNG"):
        return {
            "kind": "export", "format": "EPUB", "metadata": {"title": "Export test", "language": "pt-BR"},
            "preserve": True, "imageFormat": image_format,
            "options": "Manga|PAGED|true|false|false|50|false|LANDSCAPE|8|true",
            "chapters": [{"title": "Primeiro capítulo", "files": [{"slot": 0, "name": "01.jpg"}]}],
        }

    def create(self, manifest):
        status, body = self.request("POST", "/api/book-jobs", json.dumps(manifest).encode())
        self.assertEqual(status, 201, body)
        return "/api/book-jobs/" + json.loads(body)["id"]

    def finish(self, path, source):
        self.assertEqual(self.request("POST", path + "/inputs/0", source)[0], 200)
        self.assertEqual(self.request("POST", path + "/run", b"")[0], 202)
        for _ in range(120):
            status, data = self.request("GET", path)
            self.assertEqual(status, 200)
            result = json.loads(data)
            self.assertNotEqual(result["state"], "failed", result)
            if result["state"] == "ready":
                break
            time.sleep(0.25)
        else:
            self.fail("Book worker did not finish")
        status, output = self.request("GET", path + "/output")
        self.assertEqual(status, 200)
        self.assertEqual(len(output), result["size"])
        self.assertEqual(hashlib.sha256(output).hexdigest(), result["sha256"])
        return output

    def test_rejects_unauthorized_creation_and_manifest_path_injection(self):
        self.assertEqual(self.request("POST", "/api/book-jobs", b"{}", authorized=False)[0], 403)
        with self.assertRaises(KeyError):
            manifest = self.export_manifest()
            manifest["chapters"][0]["files"] = [{"path": "C:/some/local/file", "name": "01.jpg"}]
            _validate_manifest(manifest)

    def test_switching_storage_keeps_ready_books_and_remembers_the_new_folder(self):
        jobs = self.server.book_jobs
        jobs.settings = Path(self.directory.name) / "settings.json"
        old_root = jobs.root
        book_id = hashlib.sha256(self.token.encode("ascii")).hexdigest()[:32]
        previous = old_root / book_id
        previous.mkdir(parents=True)
        (previous / "key").write_text(self.token, "ascii")
        (previous / "ready.json").write_text('{"state":"ready"}', "utf-8")
        (previous / "output").write_bytes(b"ready book")
        selected, available = jobs.use_storage(Path(self.directory.name) / "other disk")
        self.assertEqual(jobs.root, selected)
        self.assertGreaterEqual(available, 0)
        self.assertEqual(jobs.read_storage_settings(), {"current": str(selected), "previous": [str(old_root)]})
        self.assertEqual(self.request("GET", f"/api/book-jobs/{book_id}/output"), (200, b"ready book"))
        self.token = secrets.token_hex(32)
        with patch("book_jobs.BookJobs.supported", True):
            path = self.create(self.export_manifest())
        self.assertTrue((selected / path.rsplit("/", 1)[-1]).is_dir())

    def test_checks_source_space_before_accepting_uploads(self):
        manifest = self.export_manifest()
        manifest["sourceBytes"] = 7 * 1024 ** 3
        manifest["scratchBytes"] = 2 * 1024 ** 3
        space = type("DiskUsage", (), {"free": 8 * 1024 ** 3})()
        with patch("book_jobs.BookJobs.supported", True), patch("book_jobs.shutil.disk_usage", return_value=space):
            status, body = self.request("POST", "/api/book-jobs", json.dumps(manifest).encode())
        self.assertEqual(status, 507)
        self.assertIn(b"Insufficient space on the Companion PC", body)
        self.assertFalse(any(self.server.book_jobs.root.iterdir()))

    def test_returns_disk_full_code_if_output_cannot_be_written(self):
        with patch("book_jobs.BookJobs.supported", True):
            path = self.create(self.export_manifest())
        self.assertEqual(self.request("POST", path + "/inputs/0", sample_jpg())[0], 200)
        failure = OSError(errno.ENOSPC, "The disk is full")
        with patch.object(self.server.book_jobs, "export", side_effect=failure):
            self.assertEqual(self.request("POST", path + "/run", b"")[0], 202)
            for _ in range(60):
                code, response = self.request("GET", path)
                self.assertEqual(code, 200)
                status = json.loads(response)
                if status["state"] == "failed":
                    break
                time.sleep(0.05)
            else:
                self.fail("No failure reported")
        self.assertEqual(status["errorCode"], "insufficient_storage")

    def test_same_http_client_can_start_book_after_final_upload(self):
        manifest = self.export_manifest()
        with patch("book_jobs.BookJobs.supported", True):
            path = self.create(manifest)
        headers = {"X-Reader-AI-Book-Key": self.token, "X-Reader-AI-Token": "book-test"}
        connection = HTTPConnection("127.0.0.1", self.server.server_port, timeout=3)
        try:
            connection.request("POST", path + "/inputs/0", sample_jpg(), headers)
            uploaded = connection.getresponse()
            self.assertEqual(uploaded.status, 200)
            self.assertEqual(uploaded.getheader("Connection"), "close")
            uploaded.read()
            with patch.object(self.server.book_jobs, "run") as run:
                for _ in range(2):
                    connection.request("POST", path + "/run", b"", headers)
                    started = connection.getresponse()
                    self.assertEqual(started.status, 202)
                    self.assertEqual(started.getheader("Connection"), "close")
                    started.read()
                run.assert_called_once()
        finally:
            connection.close()

    def test_export_applies_crop_png_and_landscape_and_keeps_verified_output(self):
        if not self.server.book_jobs.supported:
            self.skipTest("Book JVM is not installed")
        path = self.create(self.export_manifest())
        self.assertEqual(self.request("GET", path, key=secrets.token_hex(32))[0], 404)
        output = self.finish(path, sample_jpg())
        with zipfile.ZipFile(BytesIO(output)) as epub:
            self.assertIsNone(epub.testzip())
            self.assertEqual(epub.infolist()[0].filename, "mimetype")
            image = next(name for name in epub.namelist() if name.endswith(".png"))
            with Image.open(BytesIO(epub.read(image))) as cropped:
                self.assertLess(cropped.width, 160)
                self.assertLess(cropped.height, 200)
            opf = next(name for name in epub.namelist() if name.endswith(".opf"))
            self.assertIn(b"landscape", epub.read(opf))
        # Dropping in-process state simulates opening the app against a restarted Companion.
        self.server.book_jobs.jobs.clear()
        self.assertEqual(self.request("GET", path + "/output"), (200, output))
        self.assertEqual(self.request("DELETE", path)[0], 200)
        self.assertEqual(self.request("GET", path + "/output")[0], 404)

    def test_converter_preserves_epub_document_and_produces_verified_archive(self):
        if not self.server.book_jobs.supported:
            self.skipTest("Book JVM is not installed")
        source = BytesIO()
        text = b'<html xmlns="http://www.w3.org/1999/xhtml"><body>Keep this text.</body></html>'
        with zipfile.ZipFile(source, "w") as book:
            book.writestr("mimetype", "application/epub+zip")
            book.writestr("META-INF/container.xml", "<container/>")
            book.writestr("text.xhtml", text)
            book.writestr("cover.jpg", sample_jpg())
        path = self.create({"kind": "convert", "format": "EPUB", "metadata": {"title": "Book"}, "inputType": "EPUB"})
        output = self.finish(path, source.getvalue())
        with zipfile.ZipFile(BytesIO(output)) as epub:
            self.assertIsNone(epub.testzip())
            self.assertEqual(epub.read("text.xhtml"), text)
            self.assertEqual(epub.read("cover.jpg"), sample_jpg())

    def test_converter_renders_pdf_and_packs_epub2_on_the_pc(self):
        if not self.server.book_jobs.supported:
            self.skipTest("Book JVM is not installed")
        source = BytesIO()
        Image.new("RGB", (120, 180), "white").save(source, "PDF")
        path = self.create({"kind": "convert", "format": "EPUB2", "metadata": {"title": "PDF"}, "inputType": "PDF"})
        output = self.finish(path, source.getvalue())
        with zipfile.ZipFile(BytesIO(output)) as epub:
            self.assertIsNone(epub.testzip())
            self.assertTrue(any(name.endswith(".ncx") for name in epub.namelist()))
            self.assertEqual(sum(name.endswith(".jpg") for name in epub.namelist()), 1)
