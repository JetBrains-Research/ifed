#!/usr/bin/env python3
import argparse
import hashlib
import io
from pathlib import Path
import re
import tarfile
import zipfile


PLATFORMS = {
    "linux-x86_64": ("so", "linux-x86_64"),
    "osx-aarch64": ("dylib", "osx-aarch64"),
}
VERSION = re.compile(r"[0-9a-f]{8}")
HASH = re.compile(r"[0-9a-f]{64}")
PRIVATE_MARKERS = (b"packages.jetbrains.team", b"ifed.jbf.app", b"gs://ifed-stgn-", b"gs://ifed-prod-")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def archive_name(platform):
    return f"{platform}-cpu.tar.gz"


def required_libraries(platform):
    extension, suffix = PLATFORMS[platform]
    return {
        f"libpytorch_agent_bridge-{suffix}.{extension}",
        f"libc10.{extension}",
        f"libtorch.{extension}",
        f"libtorch_cpu.{extension}",
    }


def native_libraries(directory, platform):
    extension, _ = PLATFORMS[platform]
    files = []
    for path in sorted(directory.iterdir()):
        if path.name == "native-manifest.json":
            continue
        if path.name == f"libpytorch_agent_bridge_play-{PLATFORMS[platform][1]}.{extension}":
            continue
        if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
            raise ValueError(f"invalid native payload: {path}")
        if not re.fullmatch(rf"lib[^/]+\.{extension}(\.[0-9]+)*", path.name):
            raise ValueError(f"unexpected native payload: {path}")
        files.append(path)
    missing = required_libraries(platform) - {path.name for path in files}
    if missing:
        raise ValueError(f"missing native libraries: {', '.join(sorted(missing))}")
    return files


def notices(bridge_notices, torch_licenses):
    bridge = bridge_notices.read_text()
    marker = "nlohmann/json 3.11.3 — MIT\n"
    if marker not in bridge:
        raise ValueError("native component notices are missing the JSON license")
    files = sorted(path for path in torch_licenses.rglob("*") if path.is_file())
    if not files or not (torch_licenses / "LICENSE").is_file():
        raise ValueError("PyTorch wheel license files are missing")
    output = [
        "Third-party notices for the IFED PyTorch agent bridge archive\n",
        "The archive includes nlohmann/json, Rust tokenizer code, and PyTorch libtorch shared libraries.\n",
        bridge[bridge.index(marker):].rstrip(),
        "PyTorch wheel license files\n",
    ]
    for path in files:
        if path.is_symlink() or path.stat().st_size == 0:
            raise ValueError(f"invalid PyTorch license file: {path}")
        output.append(f"[{path.relative_to(torch_licenses).as_posix()}]\n{path.read_text().rstrip()}\n")
    return "\n\n".join(output).encode() + b"\n"


def extract_licenses(wheel, version, output_dir, record):
    prefix = f"torch-{version}.dist-info/"
    license_prefix = prefix + "licenses/"
    count = 0
    seen = set()
    with zipfile.ZipFile(wheel) as source:
        try:
            metadata = source.read(prefix + "METADATA").decode()
        except KeyError as error:
            raise ValueError("PyTorch wheel identity does not match the requested version") from error
        if f"Name: torch\n" not in metadata or f"Version: {version}\n" not in metadata:
            raise ValueError("PyTorch wheel identity does not match the requested version")
        for member in source.infolist():
            if not member.filename.startswith(license_prefix) or member.is_dir():
                continue
            relative = Path(member.filename.removeprefix(license_prefix))
            if relative.is_absolute() or not relative.parts or ".." in relative.parts or relative in seen:
                raise ValueError(f"invalid wheel license path: {member.filename}")
            seen.add(relative)
            destination = output_dir / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(source.read(member))
            count += 1
    if count == 0 or not (output_dir / "LICENSE").is_file():
        raise ValueError("PyTorch wheel has no license inventory")
    record.parent.mkdir(parents=True, exist_ok=True)
    record.write_text(f"{sha256(wheel)}  {wheel.name}\n")


def create(args):
    version = args.version_file.read_text().strip()
    if not VERSION.fullmatch(version):
        raise ValueError("invalid bridge version")
    files = native_libraries(args.native_dir, args.platform)
    notice_bytes = notices(args.bridge_notices, args.torch_licenses)
    args.output_dir.mkdir(parents=True, exist_ok=True)
    archive = args.output_dir / archive_name(args.platform)
    if archive.exists() or Path(f"{archive}.sha256").exists():
        raise ValueError(f"candidate already exists: {archive}")
    with tarfile.open(archive, "w:gz") as target:
        for path in files:
            target.add(path, arcname=path.name, recursive=False)
        target.add(args.license, arcname="LICENSE", recursive=False)
        info = tarfile.TarInfo("THIRD_PARTY_NOTICES.txt")
        info.size = len(notice_bytes)
        info.mode = 0o644
        target.addfile(info, io.BytesIO(notice_bytes))
    Path(f"{archive}.sha256").write_text(sha256(archive) + "\n")
    (args.output_dir / "bridge-version.txt").write_text(version + "\n")
    verify(archive, Path(f"{archive}.sha256"), args.platform)
    print(archive)


def verify(archive, checksum, platform):
    expected = checksum.read_text().strip()
    if not HASH.fullmatch(expected) or sha256(archive) != expected:
        raise ValueError("bridge archive checksum mismatch")
    names = set()
    extension, _ = PLATFORMS[platform]
    with tarfile.open(archive, "r:gz") as source:
        for member in source:
            if not member.isfile() or Path(member.name).name != member.name or member.name in names or member.size == 0:
                raise ValueError(f"invalid bridge archive entry: {member.name}")
            if member.name not in {"LICENSE", "THIRD_PARTY_NOTICES.txt"} and not re.fullmatch(
                rf"lib[^/]+\.{extension}(\.[0-9]+)*", member.name
            ):
                raise ValueError(f"unexpected bridge archive entry: {member.name}")
            if "_play-" in member.name:
                raise ValueError(f"tool-only library in agent bridge archive: {member.name}")
            names.add(member.name)
            with source.extractfile(member) as content:
                tail = b""
                for chunk in iter(lambda: content.read(1024 * 1024), b""):
                    current = tail + chunk
                    if any(marker in current for marker in PRIVATE_MARKERS):
                        raise ValueError(f"private endpoint in bridge archive entry: {member.name}")
                    tail = current[-32:]
        missing = (required_libraries(platform) | {"LICENSE", "THIRD_PARTY_NOTICES.txt"}) - names
        if missing:
            raise ValueError(f"missing bridge archive entries: {', '.join(sorted(missing))}")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    package = commands.add_parser("create")
    package.add_argument("--platform", choices=PLATFORMS, required=True)
    package.add_argument("--version-file", type=Path, required=True)
    package.add_argument("--native-dir", type=Path, required=True)
    package.add_argument("--bridge-notices", type=Path, required=True)
    package.add_argument("--torch-licenses", type=Path, required=True)
    package.add_argument("--license", type=Path, required=True)
    package.add_argument("--output-dir", type=Path, required=True)
    check = commands.add_parser("verify")
    check.add_argument("--platform", choices=PLATFORMS, required=True)
    check.add_argument("archive", type=Path)
    check.add_argument("checksum", type=Path)
    extract = commands.add_parser("extract-licenses")
    extract.add_argument("--wheel", type=Path, required=True)
    extract.add_argument("--version", required=True)
    extract.add_argument("--output-dir", type=Path, required=True)
    extract.add_argument("--record", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "create":
        create(args)
    elif args.command == "verify":
        verify(args.archive, args.checksum, args.platform)
    else:
        extract_licenses(args.wheel, args.version, args.output_dir, args.record)


if __name__ == "__main__":
    main()
