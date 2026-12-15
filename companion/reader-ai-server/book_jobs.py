"""Stream book inputs and verified outputs between Android and the Companion."""
from __future__ import annotations

import errno
import hashlib
import hmac
import json
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
import zipfile
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from http import HTTPStatus
from pathlib import Path
from typing import TYPE_CHECKING

from PIL import Image
from io import BytesIO
from urllib.parse import unquote
from xml.etree import ElementTree

if TYPE_CHECKING:
    from reader_ai_companion import ReaderAiRequestHandler, ReaderAiServer

_PATH = re.compile(r"/api/book-jobs(?:/([a-f0-9]{32})(?:/(run|output|inputs/[0-9]{1,5}))?)?\Z")
_CHUNK = 1024 * 1024
_MAX_IMAGE = 128 * _CHUNK
_MAX_INPUT = 128 * 1024 * _CHUNK
_MAX_MANIFEST = 16 * _CHUNK
_RETENTION = 7 * 24 * 60 * 60
_ZIP_IMAGE_TYPES = {".bmp", ".gif", ".jpg", ".jpeg", ".png", ".webp", ".avif"}
_FORMATS = {"EPUB", "EPUB2", "CBZ", "XTC", "XTCH"}


@dataclass
class BookJob:
    directory: Path
    manifest: dict
    inputs: int
    lock: threading.RLock = field(default_factory=threading.RLock)
    stop: threading.Event = field(default_factory=threading.Event)
    uploading: set[int] = field(default_factory=set)
    uploaded: dict[int, int] = field(default_factory=dict)
    uploaded_bytes: int = 0
    current: int = 0
    total: int = 0
    state: str = "uploading"
    error: str = ""
    error_code: str = ""
    skipped_crop: bool = False

    @property
    def id(self) -> str:
        return self.directory.name

    @property
    def title(self) -> str:
        return self.manifest["metadata"]["title"]

    def source(self, index: int) -> Path:
        return self.directory / f"input-{index:05d}"

    def check_active(self) -> None:
        if self.stop.is_set():
            raise InterruptedError("Book processing was canceled")

    def progress(self, current: int, total: int) -> None:
        with self.lock:
            self.current, self.total = current, total


class BookJobs:
    def __init__(
        self, server: ReaderAiServer, root: Path, worker: Path,
        settings: Path | None = None, configured_root: Path | None = None,
    ):
        self.server = server
        self.settings = settings
        saved = self.read_storage_settings()
        previous = [Path(path) for path in saved.get("previous", []) if isinstance(path, str)]
        selected = saved.get("current")
        saved_root = Path(selected) if isinstance(selected, str) else root
        self.root = configured_root or saved_root
        self.previous_roots = list(dict.fromkeys(path for path in [root, saved_root, *previous] if path != self.root))
        self.worker = worker
        self.jobs: dict[str, BookJob] = {}
        self.lock = threading.RLock()
        self.executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="grimorio-books")
        self.java = worker / "jre" / "bin" / ("java.exe" if os.name == "nt" else "java")

    def read_storage_settings(self) -> dict:
        if self.settings is None:
            return {}
        try:
            data = json.loads(self.settings.read_text("utf-8"))
            return data if isinstance(data, dict) and isinstance(data.get("previous", []), list) else {}
        except (OSError, ValueError):
            return {}

    def use_storage(self, folder: Path) -> tuple[Path, int]:
        directory = folder.resolve() / "Grimorio-book-jobs"
        directory.mkdir(exist_ok=True, parents=True)
        # Verify that the app can create and write a file before changing the active location.
        with tempfile.TemporaryFile(dir=directory) as probe:
            probe.write(b"book-workspace")
            probe.flush()
        free = shutil.disk_usage(directory).free
        with self.lock:
            previous = list(dict.fromkeys(path for path in [self.root, *self.previous_roots] if path != directory))
            if self.settings is not None:
                self.settings.parent.mkdir(exist_ok=True, parents=True)
                pending = self.settings.with_suffix(".tmp")
                pending.write_text(json.dumps({"current": str(directory), "previous": list(map(str, previous))}), "utf-8")
                pending.replace(self.settings)
            self.root, self.previous_roots = directory, previous
        return directory, free

    @property
    def supported(self) -> bool:
        return self.java.is_file() and (self.worker / "renderer.jar").is_file()

    def close(self) -> None:
        with self.lock:
            for job in list(self.jobs.values()):
                if job.state != "ready":
                    self.cancel(job)
        self.executor.shutdown(wait=False, cancel_futures=True)

    def handle(self, handler: ReaderAiRequestHandler, path: str) -> bool:
        match = _PATH.fullmatch(path)
        if not match:
            return False
        if not handler._authorize():
            handler._reject_unauthorized()
            return True
        job_id, action = match.groups()
        # An unread upload must never be interpreted as a second request.
        handler.close_connection = True
        resource_key = handler.headers.get("X-Reader-AI-Book-Key", "")
        if not re.fullmatch(r"[a-f0-9]{64}", resource_key):
            handler._send_text(HTTPStatus.FORBIDDEN, "Missing book access key")
            return True
        try:
            if handler.command == "POST" and not job_id:
                self.create(handler, resource_key)
                return True
            if job_id is None:
                raise RequestError(HTTPStatus.NOT_FOUND, "Unknown book job")
            directory, job = self.lookup(job_id, resource_key)
            if handler.command == "POST" and action == "run":
                if job is not None:
                    self.start(job)
                handler._send_json(HTTPStatus.ACCEPTED, {"state": self.status(directory, job)["state"]})
            elif handler.command == "POST" and action and action.startswith("inputs/") and job:
                self.upload(handler, job, int(action.split("/")[1]))
            elif handler.command == "GET" and action == "output":
                self.deliver(handler, directory)
            elif handler.command == "GET" and action is None:
                handler._send_json(HTTPStatus.OK, self.status(directory, job))
            elif handler.command == "DELETE" and action is None:
                if job:
                    self.cancel(job)
                else:
                    shutil.rmtree(directory)
                handler._send_json(HTTPStatus.OK, {})
            else:
                raise RequestError(HTTPStatus.NOT_FOUND, "Unknown book job action")
        except RequestError as exc:
            if exc.status >= 409 and exc.status != HTTPStatus.GONE:
                self.server.show_book_event("Exportação", str(exc), failed=True)
            handler._send_text(exc.status, str(exc))
        except (BrokenPipeError, ConnectionError, TimeoutError):
            pass
        except OSError as exc:
            status = HTTPStatus.INSUFFICIENT_STORAGE if _disk_full(exc) else HTTPStatus.INTERNAL_SERVER_ERROR
            handler._send_text(status, f"Book storage error ({exc.errno})")
        except (TypeError, ValueError, KeyError, RecursionError):
            handler._send_text(HTTPStatus.BAD_REQUEST, "Invalid book job request")
        return True

    def create(self, handler: ReaderAiRequestHandler, key: str) -> None:
        if not self.supported:
            raise RequestError(HTTPStatus.NOT_IMPLEMENTED, "The Companion book worker is unavailable")
        size = _content_length(handler, _MAX_MANIFEST)
        manifest = json.loads(_read_exact(handler, size))
        count = _validate_manifest(manifest)
        job_id = hashlib.sha256(key.encode("ascii")).hexdigest()[:32]
        with self.lock:
            self.root.mkdir(parents=True, exist_ok=True)
            self.expire()
            existing = self.root / job_id
            if existing.is_dir() and (existing / "key").read_text("ascii") == key:
                previous = self.jobs.get(job_id)
                if previous is None or previous.manifest != manifest:
                    raise RequestError(HTTPStatus.CONFLICT, "Book access key already used")
            else:
                if sum(job.state in {"uploading", "running"} for job in list(self.jobs.values())) >= 4:
                    raise RequestError(HTTPStatus.SERVICE_UNAVAILABLE, "The Companion book queue is full")
                minimum = manifest.get("sourceBytes", 0) + manifest.get("scratchBytes", 0)
                free = shutil.disk_usage(self.root).free
                if minimum > free:
                    raise RequestError(
                        HTTPStatus.INSUFFICIENT_STORAGE,
                        f"Insufficient space on the Companion PC: inputs and workspace need {minimum} bytes, {free} free",
                    )
                existing.mkdir()
                (existing / "key").write_text(key, "ascii")
                self.jobs[job_id] = BookJob(existing, manifest, count)
                self.server.show_book_event(manifest["metadata"]["title"], f"Recebendo {count} arquivo(s) do Android")
        handler._send_json(HTTPStatus.CREATED, {"id": job_id})

    def expire(self) -> None:
        cutoff = time.time() - _RETENTION
        for root in (self.root, *self.previous_roots):
            try:
                entries = list(root.iterdir())
            except OSError:
                continue
            for directory in entries:
                if not re.fullmatch(r"[a-f0-9]{32}", directory.name) or directory.is_symlink():
                    continue
                if not (directory / "key").is_file():
                    continue
                job = self.jobs.get(directory.name)
                if job and (job.uploading or job.state == "running"):
                    continue
                if directory.stat().st_mtime < cutoff:
                    self.jobs.pop(directory.name, None)
                    shutil.rmtree(directory, ignore_errors=True)

    def lookup(self, job_id: str, key: str) -> tuple[Path, BookJob | None]:
        with self.lock:
            job = self.jobs.get(job_id)
            candidates = [job.directory] if job else [root / job_id for root in (self.root, *self.previous_roots)]
        for directory in candidates:
            if directory.is_symlink():
                continue
            try:
                stored = (directory / "key").read_text("ascii")
            except OSError:
                continue
            if not hmac.compare_digest(stored, key):
                continue
            if job is None and not (directory / "ready.json").is_file():
                raise RequestError(HTTPStatus.GONE, "The Companion restarted before the book was ready")
            return directory, job
        raise RequestError(HTTPStatus.NOT_FOUND, "Book job expired or belongs to another device")

    def upload(self, handler: ReaderAiRequestHandler, job: BookJob, index: int) -> None:
        size = _content_length(handler, _MAX_INPUT)
        with job.lock:
            if job.state != "uploading" or index >= job.inputs or index in job.uploading:
                raise RequestError(HTTPStatus.CONFLICT, "Book input cannot be uploaded")
            if shutil.disk_usage(job.directory).free < size:
                raise RequestError(HTTPStatus.INSUFFICIENT_STORAGE, "Insufficient space on the Companion PC")
            job.uploading.add(index)
        destination = job.source(index)
        partial = destination.with_suffix(".part")
        started = time.monotonic()
        last_update = started
        try:
            with partial.open("wb") as output:
                remaining = size
                while remaining:
                    job.check_active()
                    data = _read_exact(handler, min(remaining, _CHUNK))
                    output.write(data)
                    remaining -= len(data)
                    now = time.monotonic()
                    if now - last_update >= 0.25:
                        self.upload_progress(job, index, size - remaining, now - started, False)
                        last_update = now
            with job.lock:
                job.check_active()
                partial.replace(destination)
                job.uploaded_bytes += size - job.uploaded.get(index, 0)
                job.uploaded[index] = size
        finally:
            partial.unlink(missing_ok=True)
            with job.lock:
                job.uploading.discard(index)
                if job.stop.is_set() and job.state != "running" and not job.uploading:
                    self.finish_cancel(job)
        self.upload_progress(job, index, size, time.monotonic() - started, True)
        # The upload is committed before the client can issue /run on the next connection.
        handler._send_json(HTTPStatus.OK, {"bytes": size})

    def upload_progress(self, job: BookJob, index: int, received: int, elapsed: float, complete: bool) -> None:
        with job.lock:
            total = job.manifest.get("sourceBytes", 0)
            count = len(job.uploaded)
            done = job.uploaded_bytes
            if not complete:
                done += received - job.uploaded.get(index, 0)
        rate = received / max(elapsed, 0.001) / _CHUNK
        details = f"{count}/{job.inputs} arquivos · {rate:.1f} MiB/s"
        if total > 0:
            details += f" · {done / _CHUNK:.0f}/{total / _CHUNK:.0f} MiB"
        self.server.show_book_progress(job.title, "Recebendo", done if total else count, total or job.inputs, details)

    def start(self, job: BookJob) -> None:
        with job.lock:
            if job.state in {"running", "ready", "failed"}:
                return
            if job.state != "uploading" or job.uploading or not all(
                job.source(index).is_file() for index in range(job.inputs)
            ):
                raise RequestError(HTTPStatus.CONFLICT, "Some book inputs are missing")
            minimum = job.manifest.get("scratchBytes", 0)
            if minimum > shutil.disk_usage(job.directory).free:
                raise RequestError(HTTPStatus.INSUFFICIENT_STORAGE, "Insufficient space for the book workspace")
            job.state = "running"
            self.server.show_book_event(job.title, "Envio concluído · aguardando processamento")
            self.executor.submit(self.run, job)

    def cancel(self, job: BookJob) -> None:
        with job.lock:
            if not job.stop.is_set() and job.state in {"uploading", "running"}:
                self.server.show_book_event(job.title, "Exportação cancelada")
            job.stop.set()
            if job.manifest.get("kind") == "convert":
                self.server.sync_client_scope(job.id, 2)
            if job.state != "running" and not job.uploading:
                self.finish_cancel(job)

    def finish_cancel(self, job: BookJob) -> None:
        self.jobs.pop(job.id, None)
        shutil.rmtree(job.directory, ignore_errors=True)

    def status(self, directory: Path, job: BookJob | None) -> dict:
        ready = directory / "ready.json"
        if ready.is_file():
            return json.loads(ready.read_text("utf-8"))
        if job is None:
            raise RequestError(HTTPStatus.GONE, "The Companion no longer has this book")
        with job.lock:
            return {
                "state": job.state, "current": job.current, "total": job.total,
                "error": job.error, "errorCode": job.error_code,
            }

    def deliver(self, handler: ReaderAiRequestHandler, directory: Path) -> None:
        ready = directory / "ready.json"
        if not ready.is_file():
            raise RequestError(HTTPStatus.CONFLICT, "Book is not finished")
        title = json.loads(ready.read_text("utf-8")).get("title") or "Exportação"
        with (directory / "output").open("rb") as file:
            size = os.fstat(file.fileno()).st_size
            handler.send_response(HTTPStatus.OK)
            handler.send_header("Content-Length", str(size))
            handler.send_header("Content-Type", "application/octet-stream")
            handler.send_header("Connection", "close")
            handler.end_headers()
            started = time.monotonic()
            last_update = started
            sent = 0
            self.server.show_book_event(title, "Enviando o arquivo final ao Android")
            try:
                while data := file.read(_CHUNK):
                    handler.wfile.write(data)
                    sent += len(data)
                    now = time.monotonic()
                    if now - last_update >= 0.25:
                        speed = sent / max(now - started, 0.001) / _CHUNK
                        self.server.show_book_progress(title, "Enviando", sent, size, f"{speed:.1f} MiB/s")
                        last_update = now
            except (ConnectionError, TimeoutError):
                self.server.show_book_event(title, "Transferência interrompida · arquivo disponível para nova tentativa", failed=True)
                raise
            self.server.show_book_event(title, f"Arquivo enviado · {size / _CHUNK:.1f} MiB")

    def run(self, job: BookJob) -> None:
        output = job.directory / "output"
        started = time.monotonic()
        try:
            job.check_active()
            self.server.show_book_event(job.title, "Processando no PC")
            if job.manifest["kind"] == "convert":
                self.convert(job, output)
            else:
                self.export(job, job.manifest, output)
            job.check_active()
            size = output.stat().st_size
            if size < 1:
                raise ValueError("Book is empty")
            fmt = job.manifest["format"]
            if fmt in {"EPUB", "EPUB2", "CBZ"}:
                with zipfile.ZipFile(output) as archive:
                    if not archive.infolist():
                        raise ValueError("Book archive contains no files")
            self.server.show_book_event(job.title, "Verificando o arquivo final")
            digest = hashlib.sha256()
            checked = 0
            updated = time.monotonic()
            with output.open("rb") as stream:
                while data := stream.read(_CHUNK):
                    job.check_active()
                    digest.update(data)
                    checked += len(data)
                    now = time.monotonic()
                    if now - updated >= 0.5:
                        self.server.show_book_progress(job.title, "Verificando", checked, size, f"{checked / _CHUNK:.0f}/{size / _CHUNK:.0f} MiB")
                        updated = now
            with job.lock:
                job.check_active()
                ready = job.directory / "ready.tmp"
                ready.write_text(json.dumps({
                    "state": "ready", "size": size, "sha256": digest.hexdigest(), "skippedCrop": job.skipped_crop,
                    "title": job.title,
                }), "utf-8")
                ready.replace(job.directory / "ready.json")
                job.state = "ready"
            self.server.show_book_event(job.title, f"Pronto para salvar · {size / _CHUNK:.1f} MiB · {time.monotonic() - started:.1f} s")
        except Exception as exc:
            output.unlink(missing_ok=True)
            with job.lock:
                job.state = "failed"
                job.error = str(exc)[:600]
                job.error_code = "insufficient_storage" if _disk_full(exc) else ""
            if not job.stop.is_set():
                self.server.show_book_event(job.title, f"Falha no processamento · {exc}", failed=True)
        finally:
            for item in job.directory.glob("input-*"):
                item.unlink(missing_ok=True)
            for folder in ("pdf", "images"):
                shutil.rmtree(job.directory / folder, ignore_errors=True)
            (job.directory / "worker.json").unlink(missing_ok=True)
            (job.directory / "worker.log").unlink(missing_ok=True)
            with job.lock:
                if job.stop.is_set():
                    self.finish_cancel(job)
                elif job.state == "ready":
                    # Completed jobs can survive a Companion restart. They no longer occupy the active queue.
                    self.jobs.pop(job.id, None)

    def run_worker(self, job: BookJob, *args: str) -> None:
        job.check_active()
        free_memory = _worker_memory()
        command = [
            str(self.java), "-Djava.awt.headless=true", f"-Xmx{free_memory}m", "-cp", str(self.worker / "*"),
            "dev.nooir.desktop.MainKt", *args,
        ]
        options = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
        log = job.directory / "worker.log"
        with log.open("wb") as pipe:
            process = subprocess.Popen(command, stdout=pipe, stderr=subprocess.STDOUT, **options)
            try:
                with log.open("r", encoding="utf-8", errors="replace") as reader:
                    while process.poll() is None:
                        self.read_progress(job, reader, args[0])
                        if job.stop.wait(0.25):
                            job.check_active()
                    self.read_progress(job, reader, args[0])
                if process.returncode:
                    with log.open("rb") as reader:
                        reader.seek(max(0, log.stat().st_size - 4096))
                        diagnostic = reader.read().decode("utf-8", "replace")
                    self.server.log_book_diagnostic(job.id, diagnostic)
                    if "GRIMORIO_BOOK_DISK_FULL" in diagnostic:
                        raise OSError(errno.ENOSPC, "Insufficient space on the Companion PC")
                    raise ValueError("The Companion could not process the book. See the Companion log for details.")
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait()

    def read_progress(self, job: BookJob, log, operation: str) -> None:
        for line in log:
            if match := re.fullmatch(r"progress (\d+) (\d+)\s*", line):
                current, total = int(match[1]), int(match[2])
                job.progress(current, total)
                label, unit = ("Lendo PDF", "páginas") if operation == "pdf" else ("Montando livro", "capítulos")
                self.server.show_book_progress(job.title, label, max(0, current - 1), total, f"{current}/{total} {unit}")
            elif line.strip() == "skipped-crop":
                job.skipped_crop = True

    def export(self, job: BookJob, manifest: dict, output: Path) -> None:
        manifest_file = job.directory / "worker.json"
        chapters = [{**chapter, "files": [
            {"name": source["name"], "path": str(job.source(source["slot"]))}
            if "slot" in source else source
            for source in chapter["files"]
        ]} for chapter in manifest["chapters"]]
        manifest_file.write_text(json.dumps({**manifest, "chapters": chapters}), "utf-8")
        self.run_worker(job, "export", str(manifest_file), str(output))

    def convert(self, job: BookJob, output: Path) -> None:
        source = job.source(0)
        kind = job.manifest["inputType"]
        title = job.manifest["metadata"]["title"]
        if kind == "EPUB":
            self.upscale_epub(job, source, output)
            return
        if kind == "PDF":
            pages = job.directory / "pdf"
            pages.mkdir()
            self.run_worker(job, "pdf", str(source), str(pages))
            inputs = _file_pages(sorted(pages.iterdir()))
            self.upscale_pages(job, title, inputs, output)
        elif kind == "ARCHIVE":
            with zipfile.ZipFile(source) as archive:
                entries = [info for info in archive.infolist() if not info.is_dir()
                           and Path(info.filename).suffix.lower() in _ZIP_IMAGE_TYPES]
                entries.sort(key=lambda info: _natural_order(info.filename))
                if not 0 < len(entries) <= 10_000:
                    raise ValueError("Unsupported archive page count")
                self.upscale_pages(job, title, ((len(entries), _read_zip_image(archive, info)) for info in entries), output)
        else:
            self.upscale_pages(job, title, _file_pages([source]), output)

    def upscale_pages(self, job: BookJob, title: str, inputs, output: Path) -> None:
        folder = job.directory / "images"
        folder.mkdir()
        images = []
        for index, (total, data) in enumerate(inputs, 1):
            job.progress(index, total)
            self.server.show_book_progress(job.title, "Aprimorando", index - 1, total, f"página {index}/{total}")
            page = folder / f"{index:05d}.jpg"
            page.write_bytes(self.upscale(job, data, "jpg", index, total))
            images.append({"name": page.name, "path": str(page)})
        self.export(job, {
            **job.manifest, "preserve": True, "options": "Manga|PAGED|false|false|false|50|false",
            "chapters": [{"title": title, "files": images}],
        }, output)

    def upscale_epub(self, job: BookJob, source: Path, output: Path) -> None:
        with zipfile.ZipFile(source) as book, zipfile.ZipFile(output, "w") as converted:
            all_entries = book.infolist()
            mime = book.getinfo("mimetype")
            if mime.file_size != 20 or book.read(mime) != b"application/epub+zip" or len(all_entries) > 100_000:
                raise ValueError("Invalid EPUB source")
            converted.writestr("mimetype", b"application/epub+zip", compress_type=zipfile.ZIP_STORED)
            images = [item for item in all_entries if _epub_image_type(item)]
            names = {item.filename for item in all_entries}
            if len(names) != len(all_entries) or "META-INF/container.xml" not in names or not images:
                raise ValueError("The EPUB has no supported raster images")
            if "META-INF/rights.xml" in names:
                raise ValueError("The EPUB is protected")
            if "META-INF/encryption.xml" in names:
                entry = book.getinfo("META-INF/encryption.xml")
                if not 0 < entry.file_size <= _CHUNK:
                    raise ValueError("Invalid EPUB encryption manifest")
                encryption = book.read(entry)
                if b"<!DOCTYPE" in encryption.upper():
                    raise ValueError("Invalid EPUB encryption manifest")
                encrypted = {
                    unquote(node.attrib.get("URI", "")).removeprefix("./").lstrip("/")
                    for node in ElementTree.fromstring(encryption).iter()
                    if node.tag.rsplit("}", 1)[-1] == "CipherReference"
                }
                if any(item.filename in encrypted for item in images):
                    raise ValueError("The EPUB images are protected")
            index = 0
            for item in all_entries:
                job.check_active()
                if item.filename == "mimetype":
                    continue
                image_type = _epub_image_type(item)
                if image_type:
                    index += 1
                    job.progress(index, len(images))
                    self.server.show_book_progress(job.title, "Aprimorando", index - 1, len(images), f"imagem {index}/{len(images)}")
                    data = self.upscale(job, _read_zip_image(book, item), image_type, index, len(images))
                    converted.writestr(item.filename, data, compress_type=zipfile.ZIP_STORED)
                else:
                    with book.open(item) as original, converted.open(item.filename, "w", force_zip64=True) as target:
                        while data := original.read(_CHUNK):
                            job.check_active()
                            target.write(data)

    def upscale(self, job: BookJob, data: bytes, output_type: str, index: int, total: int) -> bytes:
        job.check_active()
        with Image.open(BytesIO(data)) as image:
            if image.width * image.height > 48_000_000:
                raise ValueError("Source image exceeds the AI image size limit")
            if image.format not in {"JPEG", "PNG", "WEBP"}:
                buffer = BytesIO()
                image.convert("RGBA").save(buffer, format="PNG")
                data = buffer.getvalue()
                source_type = "png"
            else:
                source_type = {"JPEG": "jpg", "PNG": "png", "WEBP": "webp"}[image.format]
        model = job.manifest.get("model") or self.server.config.model_name
        self.server.sync_client_scope(job.id, 1)
        job.check_active()
        result = self.server.process_image(
            self.server.next_request_id(), data, source_type, output_type, model, 1,
            manga_title=job.manifest["metadata"]["title"], page_index=index, total_pages=total,
            client_id=job.id, scope_id=1,
        )
        job.check_active()
        expected = {"jpg": "JPEG", "png": "PNG", "webp": "WEBP"}[output_type]
        with Image.open(BytesIO(result.bytes)) as image:
            if image.format == expected:
                return result.bytes
            encoded = BytesIO()
            if expected == "JPEG":
                rgba = image.convert("RGBA")
                background = Image.new("RGB", rgba.size, "white")
                background.paste(rgba, mask=rgba.getchannel("A"))
                background.save(encoded, format=expected, quality=95)
            else:
                image.save(encoded, format=expected)
            return encoded.getvalue()


class RequestError(ValueError):
    def __init__(self, status: HTTPStatus, message: str):
        super().__init__(message)
        self.status = status


def _disk_full(error: Exception) -> bool:
    return isinstance(error, OSError) and (error.errno == errno.ENOSPC or getattr(error, "winerror", None) in {39, 112})


def _content_length(handler: ReaderAiRequestHandler, limit: int) -> int:
    raw = handler.headers.get("Content-Length")
    if raw is None:
        raise RequestError(HTTPStatus.LENGTH_REQUIRED, "A known size is required")
    size = int(raw)
    if not 0 < size <= limit:
        raise RequestError(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, "Book input exceeds the size limit")
    return size


def _read_exact(handler: ReaderAiRequestHandler, size: int) -> bytes:
    data = handler.rfile.read(size)
    if len(data) != size:
        raise RequestError(HTTPStatus.BAD_REQUEST, "Book upload was interrupted")
    return data


def _validate_manifest(data: dict) -> int:
    if not isinstance(data, dict) or data.get("format") not in _FORMATS:
        raise ValueError("Unknown export format")
    if not isinstance(data["metadata"]["title"], str) or not data["metadata"]["title"].strip():
        raise ValueError("A book title is required")
    for field in ("sourceBytes", "scratchBytes"):
        size = data.get(field, 0)
        if type(size) is not int or not 0 <= size <= 2**63 - 1:
            raise ValueError("Invalid book storage size")
    if data["kind"] == "convert":
        if data["inputType"] not in {"EPUB", "PDF", "ARCHIVE", "IMAGE"} or data["format"] not in {"EPUB", "EPUB2"}:
            raise ValueError("Invalid converter options")
        return 1
    if data["kind"] != "export" or not isinstance(data["preserve"], bool):
        raise ValueError("Unknown book operation")
    slots = []
    chapters = data["chapters"]
    if not 0 < len(chapters) <= 10_000:
        raise ValueError("Invalid chapter count")
    for chapter in chapters:
        if not chapter["files"] or not isinstance(chapter["title"], str):
            raise ValueError("Invalid chapter")
        for item in chapter["files"]:
            if type(item["slot"]) is not int or not isinstance(item["name"], str) or not item["name"]:
                raise ValueError("Invalid source slot")
            slots.append(item["slot"])
    if not 0 < len(slots) <= 50_000 or sorted(slots) != list(range(len(slots))):
        raise ValueError("Invalid chapter inputs")
    return len(slots)


def _read_zip_image(archive: zipfile.ZipFile, item: zipfile.ZipInfo) -> bytes:
    if not 0 < item.file_size <= _MAX_IMAGE:
        raise ValueError("Book image exceeds the size limit")
    return archive.read(item)


def _file_pages(files: list[Path]):
    for file in files:
        if not 0 < file.stat().st_size <= _MAX_IMAGE:
            raise ValueError("Book image exceeds the size limit")
        yield len(files), file.read_bytes()


def _epub_image_type(item: zipfile.ZipInfo) -> str | None:
    if item.is_dir() or item.filename.startswith("META-INF/"):
        return None
    return {".png": "png", ".jpg": "jpg", ".jpeg": "jpg"}.get(Path(item.filename).suffix.lower())


def _natural_order(name: str) -> list:
    return [int(part) if index % 2 else part for index, part in enumerate(re.split(r"(\d+)", name.casefold()))]


def _worker_memory() -> int:
    if os.name != "nt":
        return 1200
    import ctypes
    class MemoryStatus(ctypes.Structure):
        _fields_ = [("length", ctypes.c_ulong), ("load", ctypes.c_ulong),
                    ("total", ctypes.c_ulonglong), ("available", ctypes.c_ulonglong)] + [
            (f"other{index}", ctypes.c_ulonglong) for index in range(5)
        ]
    memory = MemoryStatus()
    memory.length = ctypes.sizeof(memory)
    if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory)):
        return min(3072, max(768, memory.available // (3 * _CHUNK)))
    return 1200
