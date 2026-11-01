#!/usr/bin/env python3
import io
import shutil
import sys
import zipfile
from pathlib import Path


BRIDGES = ("libpytorch_bridge-osx-aarch64.dylib", "libpytorch_bridge-linux-x86_64.so")
WORKER_JAR = "embedded/server-worker.jar"


def add_bridges(source: zipfile.ZipFile, target: zipfile.ZipFile, bridges: tuple[Path, Path]) -> None:
    for entry in source.infolist():
        if entry.filename.startswith("libpytorch_bridge-"):
            continue
        if entry.is_dir():
            target.writestr(entry, b"")
            continue
        with source.open(entry) as src, target.open(entry, "w") as dst:
            shutil.copyfileobj(src, dst)
    for name, path in zip(BRIDGES, bridges):
        target.write(path, name, compress_type=zipfile.ZIP_DEFLATED)


def assemble(source: Path, target: Path, mac_bridge: Path, linux_bridge: Path) -> None:
    for path in (mac_bridge, linux_bridge):
        if not path.is_file() or path.stat().st_size == 0:
            raise ValueError(f"Missing server bridge: {path}")
    with zipfile.ZipFile(source) as input_jar, zipfile.ZipFile(target, "w", allowZip64=True) as output_jar:
        if WORKER_JAR not in input_jar.namelist():
            raise ValueError(f"Missing {WORKER_JAR} in CLI JAR")
        for entry in input_jar.infolist():
            if entry.filename == WORKER_JAR:
                worker = io.BytesIO()
                with zipfile.ZipFile(io.BytesIO(input_jar.read(entry)), "r") as input_worker, \
                     zipfile.ZipFile(worker, "w", allowZip64=True) as output_worker:
                    add_bridges(input_worker, output_worker, (mac_bridge, linux_bridge))
                output_jar.writestr(entry, worker.getvalue())
            elif entry.filename.startswith("libpytorch_bridge-"):
                continue
            elif entry.is_dir():
                output_jar.writestr(entry, b"")
            else:
                with input_jar.open(entry) as src, output_jar.open(entry, "w") as dst:
                    shutil.copyfileobj(src, dst)
        for name, path in zip(BRIDGES, (mac_bridge, linux_bridge)):
            output_jar.write(path, name, compress_type=zipfile.ZIP_DEFLATED)


if __name__ == "__main__":
    try:
        if len(sys.argv) != 5:
            raise ValueError("usage: assemble-cli-jar.py <source-jar> <output-jar> <mac-bridge> <linux-bridge>")
        assemble(*(Path(arg) for arg in sys.argv[1:]))
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        raise SystemExit(str(error)) from error
