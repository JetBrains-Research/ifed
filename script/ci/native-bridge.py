#!/usr/bin/env python3
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
MANIFEST = "native-manifest.json"
INPUTS = (
    "engine/pytorch/agent/src/main/cpp",
    "engine/pytorch/agent/src/main/java/NativeBridge.java",
    "engine/pytorch/agent/src/main/rust/Cargo.toml",
    "engine/pytorch/agent/src/main/rust/Cargo.lock",
    "engine/pytorch/agent/src/main/rust/src",
    "engine/pytorch/agent/native-api.json",
    "engine/pytorch/agent/generate_bindings.py",
    "engine/pytorch/python/abi/agent/pyproject.toml",
    "engine/pytorch/python/abi/agent/src/ifed_agent_abi/_bindings.py",
    "engine/pytorch/agent/CMakeLists.txt",
    "engine/pytorch/agent/build.gradle.kts",
    "buildSrc/src",
    "buildSrc/build.gradle.kts",
    "buildSrc/settings.gradle.kts",
    "build.gradle.kts",
    "settings.gradle.kts",
    "gradle.properties",
    "gradle",
    "gradlew",
    "script/ci/native-bridge.py",
)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def encoded(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":")).encode()


def file_digest(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def source_digest(root=ROOT):
    files = {}
    for name in INPUTS:
        path = root / name
        if not path.exists():
            raise ValueError(f"missing native build input: {name}")
        for entry in sorted(path.rglob("*") if path.is_dir() else [path]):
            if entry.is_file():
                files[entry.relative_to(root).as_posix()] = file_digest(entry)
    return digest(encoded(files))


def context(root=ROOT):
    system = platform.system()
    arch = {"amd64": "x86_64", "aarch64": "arm64"}.get(platform.machine(), platform.machine())
    return {
        "format": 1,
        "sources": source_digest(root),
        "system": system,
        "arch": arch,
        "variant": os.environ.get("LIBTORCH_VARIANT", "cpu"),
        "os": Path("/etc/os-release").read_text() if system == "Linux" else platform.mac_ver()[0],
    }


def build_identity(root=ROOT):
    identity = context(root)
    identity["toolchain"] = {
        tool: subprocess.check_output(command, stderr=subprocess.STDOUT, text=True).strip()
        for tool, command in {
            "cxx": [os.environ.get("CXX", "c++"), "--version"],
            "cmake": ["cmake", "--version"],
            "rust": ["rustc", "-vV"],
            "cargo": ["cargo", "--version"],
            "java": ["java", "-version"],
        }.items()
    }
    identity["flags"] = {name: os.environ.get(name, "") for name in (
        "CC", "CXX", "CFLAGS", "CXXFLAGS", "CPPFLAGS", "LDFLAGS", "RUSTFLAGS",
        "CARGO_BUILD_TARGET", "CMAKE_GENERATOR", "MACOSX_DEPLOYMENT_TARGET",
    )}
    return identity


def required_libraries(identity):
    system, arch = identity["system"], identity["arch"]
    if system == "Linux" and arch == "x86_64":
        suffix, ext = "linux-x86_64", "so"
    elif system == "Darwin" and arch == "arm64":
        suffix, ext = "osx-aarch64", "dylib"
    else:
        raise ValueError(f"unsupported prepared native platform: {system}/{arch}")
    return {
        f"libpytorch_agent_bridge-{suffix}.{ext}",
        f"libpytorch_agent_bridge_play-{suffix}.{ext}",
        f"libc10.{ext}", f"libtorch.{ext}", f"libtorch_cpu.{ext}",
    }


def payload(directory, identity):
    files = {}
    for path in sorted(directory.iterdir()):
        if path.name == MANIFEST:
            continue
        if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
            raise ValueError(f"invalid native library: {path}")
        files[path.name] = file_digest(path)
    missing = required_libraries(identity) - files.keys()
    if missing:
        raise ValueError(f"missing native libraries: {', '.join(sorted(missing))}")
    return files


def seal(directory, identity):
    manifest = {"identity": identity, "files": payload(directory, identity)}
    (directory / MANIFEST).write_bytes(encoded(manifest) + b"\n")


def verify(directory, fingerprint, root=ROOT):
    manifest = json.loads((directory / MANIFEST).read_text())
    identity = manifest["identity"]
    if digest(encoded(identity)) != fingerprint:
        raise ValueError("prepared native fingerprint does not match the requested build")
    for key, value in context(root).items():
        if identity.get(key) != value:
            raise ValueError(f"prepared native {key} does not match this checkout or platform")
    if manifest["files"] != payload(directory, identity):
        raise ValueError("prepared native library checksums do not match the manifest")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("fingerprint")
    commands.add_parser("seal").add_argument("directory", type=Path)
    check = commands.add_parser("verify")
    check.add_argument("directory", type=Path)
    check.add_argument("--fingerprint", required=True)
    args = parser.parse_args()
    if args.command == "fingerprint":
        print(digest(encoded(build_identity())))
    elif args.command == "seal":
        seal(args.directory, build_identity())
    else:
        verify(args.directory, args.fingerprint)
        print("Prepared native bridge verified")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(f"native bridge: {error}")
