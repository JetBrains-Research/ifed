#!/usr/bin/env python3
import hashlib
import io
import re
import shutil
import sys
import tarfile
import tempfile
import zipfile
from pathlib import Path


PRIVATE_MARKERS = (
    b"packages.jetbrains.team",
    b"ifed.jbf.app",
    b"jetbrains-fed-compute",
    b"gke-dev-dws-jbr",
    b"ifed-stgn",
    b"ifed-prod",
)
REQUIRED = {"ifed/ifed", "ifed/ifed.jar", "ifed/LICENSE", "ifed/THIRD_PARTY_NOTICES.txt"}


def check(archive: Path) -> None:
    match = re.fullmatch(r"ifed-(\d{6}\.([0-9a-f]{8}))\.tar\.gz", archive.name)
    if not match:
        raise ValueError(f"Invalid CLI archive name: {archive.name}")
    with archive.open("rb") as source:
        checksum = hashlib.file_digest(source, "sha256").hexdigest()
    if archive.with_name(archive.name + ".sha256").read_text().strip() != f"{checksum}  {archive.name}":
        raise ValueError("CLI archive checksum mismatch")

    with tempfile.TemporaryDirectory() as temporary:
        jar_path = Path(temporary) / "ifed.jar"
        with tarfile.open(archive, "r:gz") as bundle:
            members = bundle.getmembers()
            names = {member.name for member in members if member.isfile()}
            if names != REQUIRED or any(
                not (member.isfile() or (member.isdir() and member.name.rstrip("/") == "ifed"))
                for member in members
            ):
                raise ValueError(f"Unexpected CLI archive entries: {sorted(names)}")
            if not bundle.getmember("ifed/ifed").mode & 0o111:
                raise ValueError("CLI launcher is not executable")
            for name in REQUIRED - {"ifed/ifed.jar"}:
                data = bundle.extractfile(name).read()
                if name == "ifed/ifed" and not data.startswith(b"#!/usr/bin/env bash\n"):
                    raise ValueError("CLI launcher is invalid")
                if name == "ifed/LICENSE" and b"Apache License" not in data[:128]:
                    raise ValueError("IFED license is missing")
                if name == "ifed/THIRD_PARTY_NOTICES.txt" and not data.strip():
                    raise ValueError("Third-party notices are empty")
            with bundle.extractfile("ifed/ifed.jar") as source, jar_path.open("wb") as target:
                shutil.copyfileobj(source, target)

        with jar_path.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest()[:8] != match.group(2):
                raise ValueError("CLI JAR does not match the archive version")
        with zipfile.ZipFile(jar_path) as shaded:
            bridges = ("libpytorch_bridge-osx-aarch64.dylib", "libpytorch_bridge-linux-x86_64.so")
            for bridge in bridges:
                if bridge not in shaded.namelist() or not shaded.getinfo(bridge).file_size:
                    raise ValueError(f"Missing server bridge in CLI JAR: {bridge}")
            for worker_name in ("embedded/server-worker.jar", "embedded/agent-worker.jar"):
                if worker_name not in shaded.namelist():
                    raise ValueError(f"Missing {worker_name} in CLI JAR")
                with zipfile.ZipFile(io.BytesIO(shaded.read(worker_name))) as worker:
                    if worker_name.endswith("server-worker.jar"):
                        for bridge in bridges:
                            if bridge not in worker.namelist() or worker.read(bridge) != shaded.read(bridge):
                                raise ValueError(f"Missing or mismatched server bridge in worker JAR: {bridge}")
                    for entry in worker.infolist():
                        if entry.is_dir():
                            continue
                        data = worker.read(entry)
                        for marker in PRIVATE_MARKERS:
                            if marker in data:
                                raise ValueError(f"Private endpoint in {worker_name}: {entry.filename}: {marker.decode()}")
            for entry in shaded.infolist():
                if entry.is_dir():
                    continue
                data = shaded.read(entry)
                for marker in PRIVATE_MARKERS:
                    if marker in data:
                        raise ValueError(f"Private endpoint in CLI JAR: {entry.filename}: {marker.decode()}")


if __name__ == "__main__":
    try:
        check(Path(sys.argv[1]))
    except (OSError, ValueError, tarfile.TarError, zipfile.BadZipFile) as error:
        raise SystemExit(str(error)) from error
