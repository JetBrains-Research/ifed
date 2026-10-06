#!/usr/bin/env python3
import argparse
import hashlib
import platform
from pathlib import Path
import re
import shutil
import tarfile


def unpack(archive, checksum, directory):
    expected = checksum.read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        raise ValueError("invalid bridge archive checksum")
    digest = hashlib.sha256()
    with archive.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != expected:
        raise ValueError("bridge archive checksum mismatch")
    with tarfile.open(archive, "r:gz") as source:
        members = source.getmembers()
        for member in members:
            name = member.name.removeprefix("./")
            if member.isdir() and name in ("", "."):
                continue
            if not member.isfile() or not name or Path(name).name != name:
                raise ValueError(f"invalid bridge archive entry: {member.name}")
        directory.mkdir(parents=True, exist_ok=True)
        for member in members:
            if member.isfile():
                with source.extractfile(member) as stream:
                    with (directory / Path(member.name).name).open("wb") as output:
                        shutil.copyfileobj(stream, output)


def verify(directory, version_file, expected_file):
    version = version_file.read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{8}", version) or version != expected_file.read_text().strip():
        raise ValueError("seeded bridge version does not match this checkout")
    arch = {"amd64": "x86_64", "arm64": "aarch64"}.get(platform.machine(), platform.machine())
    if platform.system() != "Linux" or arch not in ("x86_64", "aarch64"):
        raise ValueError("seeded bridge requires Linux x86_64 or aarch64")
    required = {f"libpytorch_agent_bridge-linux-{arch}.so",
                f"libpytorch_agent_bridge_play-linux-{arch}.so",
                "libc10.so", "libtorch.so", "libtorch_cpu.so"}
    for path in directory.iterdir():
        if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
            raise ValueError(f"invalid seeded native library: {path.name}")
    missing = required - {path.name for path in directory.iterdir()}
    if missing:
        raise ValueError(f"missing seeded native libraries: {', '.join(sorted(missing))}")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    extract = commands.add_parser("unpack")
    extract.add_argument("archive", type=Path)
    extract.add_argument("checksum", type=Path)
    extract.add_argument("directory", type=Path)
    check = commands.add_parser("verify")
    check.add_argument("directory", type=Path)
    check.add_argument("version_file", type=Path)
    check.add_argument("expected_file", type=Path)
    args = parser.parse_args()
    if args.command == "unpack":
        unpack(args.archive, args.checksum, args.directory)
    else:
        verify(args.directory, args.version_file, args.expected_file)


if __name__ == "__main__":
    main()
