"""Compile the Android e-reader algorithms with desktop I/O and AWT imaging."""
from __future__ import annotations

import argparse
import os
import shutil
import subprocess
from pathlib import Path


def main() -> None:
    cli = argparse.ArgumentParser()
    cli.add_argument("output", type=Path)
    cli.add_argument("--kotlinc", required=True, type=Path)
    cli.add_argument("--dependencies", required=True, type=Path)
    options = cli.parse_args()
    local = Path(__file__).resolve().parent
    app = local.parents[2] / "app/src/main/java/dev/nooir"
    output = options.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    generated = output.parent / "book-generated"
    generated.mkdir(exist_ok=True)
    inputs = [*sorted((app / "bridge").glob("*.kt")), *sorted(local.glob("*.kt"))]
    for name in ("AndroidPageSource", "EpubPageImages", "EreaderArchive", "MangaConversionOptions", "PanelDiagnosticArchive"):
        source = (app / "mangabridge" / f"{name}.kt").read_text(encoding="utf-8")
        source = source.replace("import android.", "import dev.nooir.desktop.")
        if name == "AndroidPageSource":
            source = source.replace("import dev.nooir.desktop.provider.OpenableColumns\n", "")
            start = source.index("    private fun name(uri: Uri): String {")
            end = source.index("\n    fun pages(", start)
            source = source[:start] + "    private fun name(uri: Uri): String = uri.filename\n" + source[end:]
            source = source.replace("class AndroidPageSource(", "internal class AndroidPageSource(")
        elif name == "PanelDiagnosticArchive":
            source = source.replace("class PanelDiagnosticArchive", "internal class PanelDiagnosticArchive", 1)
        target = generated / f"{name}.kt"
        target.write_text(source, encoding="utf-8")
        inputs.append(target)
    libs = sorted(options.dependencies.resolve().glob("*.jar"))
    if not libs:
        raise RuntimeError("Book worker dependencies are missing")
    work = generated / "sources.args"
    kotlin_home = options.kotlinc.resolve().parents[1]
    config = [
        "-kotlin-home", kotlin_home.as_posix(), "-classpath", os.pathsep.join(jar.as_posix() for jar in libs),
        "-jvm-target", "17", "-include-runtime", "-d", (output / "renderer.jar").as_posix(),
        *(source.resolve().as_posix() for source in inputs),
    ]
    work.write_text("\n".join('"' + value + '"' for value in config), encoding="utf-8")
    java_home = Path(os.environ["JAVA_HOME"])
    extension = ".exe" if os.name == "nt" else ""
    subprocess.run([
        str(java_home / "bin" / f"java{extension}"), "-cp", str(kotlin_home / "lib" / "*"),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", f"@{work}",
    ], check=True)
    for jar in libs:
        shutil.copy2(jar, output / jar.name)
    jlink = java_home / "bin" / f"jlink{extension}"
    if not (output / "jre/bin" / f"java{extension}").is_file():
        subprocess.run([
            str(jlink), "--add-modules", "java.desktop,java.logging,java.xml,jdk.charsets,jdk.crypto.ec",
            "--output", str(output / "jre"), "--strip-debug", "--no-man-pages", "--no-header-files",
        ], check=True)


if __name__ == "__main__":
    main()
