#!/usr/bin/env python3
"""Exercise the bundled RF-DETR weights through the frozen Companion itself."""

from __future__ import annotations

import argparse
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import socket
import subprocess
from tempfile import TemporaryDirectory
import time

from test_bubble_zoom import contour_mask, dialogue_page, fetch_contour


def verify(executable: Path) -> None:
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    with TemporaryDirectory(prefix="grimorio-bubble-smoke-") as directory:
        log_path = Path(directory) / "smoke-output.log"
        config_path = Path(directory) / "reader_ai_server.json"
        config_path.write_text("{}", encoding="utf-8")
        with log_path.open("w+", encoding="utf-8", errors="replace") as log:
            process = subprocess.Popen(
                [
                    str(executable.resolve()), "--mode", "mock_copy", "--skip-self-update",
                    "--config", str(config_path), "--host", "127.0.0.1", "--port", str(port),
                    "--token", "bubble-zoom-smoke",
                ],
                cwd=directory,
                stdout=log,
                stderr=subprocess.STDOUT,
            )
            try:
                wait_for_port(process, port)
                connection = HTTPConnection("127.0.0.1", port, timeout=60)
                try:
                    connection.request(
                        "POST", "/api/bubble-zoom", dialogue_page(),
                        {"Content-Type": "image/png", "X-Reader-AI-Token": "bubble-zoom-smoke"},
                    )
                    response = connection.getresponse()
                    body = response.read()
                finally:
                    connection.close()
                if response.status != 200:
                    raise RuntimeError(f"Packaged Bubble Zoom failed with HTTP {response.status}: {body!r}")
                payload = json.loads(body)
                kinds = {region["kind"] for region in payload["regions"]}
                if payload["version"] != 1 or kinds != {"panel", "text"}:
                    raise RuntimeError(f"Unexpected packaged Bubble Zoom response: {payload!r}")
                print(f"Packaged inference through {payload['provider']}: {len(payload['regions'])} page regions")
                status, body = fetch_contour(port, "bubble-zoom-smoke")
                if status != 200:
                    raise RuntimeError(f"Packaged contour inference failed with HTTP {status}: {body!r}")
                with contour_mask(body) as mask:
                    if mask.size != (192, 192) or mask.getpixel((96, 96)) != 255 or mask.getpixel((0, 0)) != 0:
                        raise RuntimeError("The packaged contour did not preserve dialogue and drop the background")
                print("Packaged SAM 2.1 contour inference passed")
            except Exception:
                log.seek(0)
                print(log.read())
                raise
            finally:
                if process.poll() is None:
                    if os.name == "nt":
                        subprocess.run(
                            ["taskkill", "/PID", str(process.pid), "/T", "/F"],
                            check=False,
                            capture_output=True,
                            timeout=15,
                        )
                    else:
                        process.terminate()
                process.wait(timeout=20)


def wait_for_port(process: subprocess.Popen, port: int) -> None:
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"Packaged Companion exited with code {process.returncode}")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=.5):
                return
        except OSError:
            time.sleep(.25)
    raise TimeoutError("Packaged Companion did not start")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("executable", type=Path)
    verify(parser.parse_args().executable)
