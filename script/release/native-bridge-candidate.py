#!/usr/bin/env python3
import argparse
import hashlib
import io
from pathlib import Path
import re
import shutil
import tarfile
import zipfile


PLATFORMS = {
    "linux-x86_64": ("so", "linux-x86_64"),
    "osx-aarch64": ("dylib", "osx-aarch64"),
}
VERSION = re.compile(r"[0-9a-f]{8}")
HASH = re.compile(r"[0-9a-f]{64}")
WHEEL_RECORD = re.compile(r"([0-9a-f]{64})  (torch-[^/\s]+\.whl)\n")
PRIVATE_MARKERS = (b"packages.jetbrains.team", b"ifed.jbf.app", b"gs://ifed-stgn-", b"gs://ifed-prod-")
GCC_SOURCE_NAME = "gcc-8.5.0-28.el8_10.alma.1.src.rpm"
GCC_SOURCE_URL = f"https://vault.almalinux.org/8.10/BaseOS/Source/Packages/{GCC_SOURCE_NAME}"
GCC_SOURCE_SHA256 = "c94dbbd2cd6d5d01a5a6822ea18f8ce34942c25a80e17b4682d547d5e652dbd0"
GCC_LIBGOMP_SHA256 = "f733ebed9b7c97455da2016283fc0d2e6715d42bdcce3104dea6a58c93762ee2"
GCC_LICENSE_SHA256 = {
    "COPYING3": "8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903",
    "COPYING.RUNTIME": "28e85c5aa4af9b4f1dfe6b4817aa3eefb3eaaee7fd735045016f29ccf50276a1",
}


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
    required = {
        f"libpytorch_agent_bridge-{suffix}.{extension}",
        f"libc10.{extension}",
        f"libtorch.{extension}",
        f"libtorch_cpu.{extension}",
    }
    if platform == "linux-x86_64":
        required.add("libgomp.so.1")
    return required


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
    if platform == "linux-x86_64" and sha256(directory / "libgomp.so.1") != GCC_LIBGOMP_SHA256:
        raise ValueError("Linux libgomp differs from the reviewed source build")
    return files


def gcc_notice(gcc_licenses, version):
    if gcc_licenses is None:
        raise ValueError("GCC license files are required for Linux")
    licenses = {}
    for name, expected in GCC_LICENSE_SHA256.items():
        path = gcc_licenses / name
        if sha256(path) != expected:
            raise ValueError(f"GCC license file changed: {name}")
        licenses[name] = path.read_text()
    source_asset = f"https://github.com/JetBrains-Research/ifed/releases/download/native-bridge-v{version}/{GCC_SOURCE_NAME}"
    return "\n\n".join((
        "GNU libgomp 8.5.0-28.el8_10.alma.1 — GPL-3.0-or-later WITH GCC-exception-3.1",
        f"Bundled libgomp.so.1 SHA-256: {GCC_LIBGOMP_SHA256}",
        f"Corresponding source: {source_asset}\nSource SHA-256: {GCC_SOURCE_SHA256}\nOriginal source: {GCC_SOURCE_URL}",
        *(f"[{name}]\n{licenses[name]}[/{name}]" for name in GCC_LICENSE_SHA256),
    ))


def notices(bridge_notices, torch_licenses, platform, gcc_licenses, version):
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
    if platform == "linux-x86_64":
        output.append(gcc_notice(gcc_licenses, version))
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
    notice_bytes = notices(args.bridge_notices, args.torch_licenses, args.platform, args.gcc_licenses, version)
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
    notice_bytes = b""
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
                digest = hashlib.sha256()
                for chunk in iter(lambda: content.read(1024 * 1024), b""):
                    digest.update(chunk)
                    if member.name == "THIRD_PARTY_NOTICES.txt":
                        notice_bytes += chunk
                    current = tail + chunk
                    if any(marker in current for marker in PRIVATE_MARKERS):
                        raise ValueError(f"private endpoint in bridge archive entry: {member.name}")
                    tail = current[-32:]
                if platform == "linux-x86_64" and member.name == "libgomp.so.1" and digest.hexdigest() != GCC_LIBGOMP_SHA256:
                    raise ValueError("Linux libgomp differs from the reviewed source build")
        missing = (required_libraries(platform) | {"LICENSE", "THIRD_PARTY_NOTICES.txt"}) - names
        if missing:
            raise ValueError(f"missing bridge archive entries: {', '.join(sorted(missing))}")
        if platform == "linux-x86_64":
            if GCC_SOURCE_SHA256.encode() not in notice_bytes or GCC_SOURCE_URL.encode() not in notice_bytes:
                raise ValueError("Linux libgomp source and licenses are missing from notices")
            for name, expected in GCC_LICENSE_SHA256.items():
                marker = f"[{name}]\n".encode()
                end = f"[/{name}]".encode()
                if marker not in notice_bytes or end not in notice_bytes:
                    raise ValueError(f"Linux libgomp license is missing: {name}")
                license_bytes = notice_bytes.split(marker, 1)[1].split(end, 1)[0]
                if hashlib.sha256(license_bytes).hexdigest() != expected:
                    raise ValueError(f"Linux libgomp license changed: {name}")


def assemble_release(linux, macos, output, commit, torch_version):
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("invalid source commit")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", torch_version):
        raise ValueError("invalid PyTorch version")
    versions = set()
    wheels = {}
    for platform, directory in (("linux-x86_64", linux), ("osx-aarch64", macos)):
        archive = directory / archive_name(platform)
        checksum = Path(f"{archive}.sha256")
        verify(archive, checksum, platform)
        version = (directory / "bridge-version.txt").read_text().strip()
        if not VERSION.fullmatch(version):
            raise ValueError(f"invalid {platform} bridge version")
        versions.add(version)
        wheel_record = (directory / "torch-wheel.sha256").read_text()
        match = WHEEL_RECORD.fullmatch(wheel_record)
        if not match:
            raise ValueError(f"invalid {platform} PyTorch wheel provenance")
        expected_prefix = f"torch-{torch_version}{'+cpu' if platform == 'linux-x86_64' else ''}-"
        if not match.group(2).startswith(expected_prefix):
            raise ValueError(f"wrong {platform} PyTorch wheel version")
        wheels[platform] = wheel_record.strip()
    if len(versions) != 1:
        raise ValueError("platform bridge versions differ")
    version = versions.pop()
    if output.exists() and any(output.iterdir()):
        raise ValueError("release output is not empty")
    output.mkdir(parents=True, exist_ok=True)
    for platform, directory in (("linux-x86_64", linux), ("osx-aarch64", macos)):
        archive = directory / archive_name(platform)
        shutil.copy2(archive, output / archive.name)
        shutil.copy2(Path(f"{archive}.sha256"), output / f"{archive.name}.sha256")
        (output / f"torch-wheel-{platform}.sha256").write_text(wheels[platform] + "\n")
    (output / "bridge-version.txt").write_text(version + "\n")
    notes = [
        f"Native bridge {version}",
        "",
        f"Source commit: {commit}",
        "Platforms: Linux x86_64 CPU and macOS arm64 CPU.",
        "Verify each archive against its attached SHA-256 file.",
        "",
        "PyTorch wheel provenance:",
        *(f"- {platform}: {wheels[platform]}" for platform in ("linux-x86_64", "osx-aarch64")),
        "",
        f"Bundled Linux libgomp corresponding source: {GCC_SOURCE_NAME}",
        f"Source SHA-256: {GCC_SOURCE_SHA256}",
        f"Original source: {GCC_SOURCE_URL}",
    ]
    (output / "release-notes.md").write_text("\n".join(notes) + "\n")
    print(f"native-bridge-v{version}")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    package = commands.add_parser("create")
    package.add_argument("--platform", choices=PLATFORMS, required=True)
    package.add_argument("--version-file", type=Path, required=True)
    package.add_argument("--native-dir", type=Path, required=True)
    package.add_argument("--bridge-notices", type=Path, required=True)
    package.add_argument("--torch-licenses", type=Path, required=True)
    package.add_argument("--gcc-licenses", type=Path)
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
    release = commands.add_parser("assemble-release")
    release.add_argument("--linux", type=Path, required=True)
    release.add_argument("--macos", type=Path, required=True)
    release.add_argument("--output", type=Path, required=True)
    release.add_argument("--commit", required=True)
    release.add_argument("--torch-version", required=True)
    args = parser.parse_args()
    if args.command == "create":
        create(args)
    elif args.command == "verify":
        verify(args.archive, args.checksum, args.platform)
    elif args.command == "assemble-release":
        assemble_release(args.linux, args.macos, args.output, args.commit, args.torch_version)
    else:
        extract_licenses(args.wheel, args.version, args.output_dir, args.record)


if __name__ == "__main__":
    main()
