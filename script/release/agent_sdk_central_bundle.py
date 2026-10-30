#!/usr/bin/env python3
import argparse
import base64
import hashlib
import io
import os
import re
import subprocess
import tarfile
import tempfile
import zipfile
from pathlib import Path
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[2]
GROUP_PATH = Path("org/jetbrains/ifed/agent-sdk")
MARKERS = (b"ifed.jbf.app", b"packages.jetbrains.team", b"gs://ifed-stgn-", b"gs://ifed-prod-")
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def version_files(stage: Path, version: str) -> dict[Path, Path]:
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("SDK version must be numeric major.minor.patch")
    directory = GROUP_PATH / version
    names = [f"agent-sdk-{version}{suffix}" for suffix in (".jar", "-sources.jar", "-javadoc.jar", ".pom")]
    if not (stage / directory).is_dir():
        raise ValueError("SDK stage directory is missing")
    actual = set((stage / directory).iterdir())
    expected = {stage / directory / name for name in names}
    if actual != expected or any(not path.is_file() or path.stat().st_size == 0 for path in expected):
        raise ValueError(f"SDK stage must contain exactly the four publication files: {sorted(path.name for path in expected)}")
    return {directory / name: stage / directory / name for name in names}


def scan_jar(jar: zipfile.ZipFile) -> None:
    for name in jar.namelist():
        if name.endswith("/"):
            continue
        content = jar.read(name)
        if any(marker in content for marker in MARKERS):
            raise ValueError(f"Hosted marker in {name}")
        if name == "embedded/agent-worker.jar":
            with zipfile.ZipFile(io.BytesIO(content)) as worker:
                scan_jar(worker)


def verify_stage(stage: Path, version: str) -> dict[Path, Path]:
    files = version_files(stage, version)
    base = GROUP_PATH / version / f"agent-sdk-{version}"
    pom = ElementTree.parse(stage / f"{base}.pom").getroot()
    if any(marker in (stage / f"{base}.pom").read_bytes() for marker in MARKERS):
        raise ValueError("Hosted marker in SDK POM")
    for field, expected in (("groupId", "org.jetbrains.ifed"), ("artifactId", "agent-sdk"), ("version", version)):
        node = pom.find(f"m:{field}", NS)
        if node is None or node.text != expected:
            raise ValueError(f"SDK POM {field} does not match the release")
    license_text = (ROOT / "LICENSE").read_bytes()
    notice_text = (ROOT / "agent/factory/THIRD_PARTY_NOTICES.txt").read_bytes()
    for suffix in (".jar", "-sources.jar", "-javadoc.jar"):
        with zipfile.ZipFile(stage / f"{base}{suffix}") as jar:
            if jar.read("META-INF/ifed/LICENSE") != license_text:
                raise ValueError(f"SDK {suffix} license differs from source")
            if jar.read("META-INF/ifed/THIRD_PARTY_NOTICES.txt") != notice_text:
                raise ValueError(f"SDK {suffix} notices differ from source")
            scan_jar(jar)
            if suffix == ".jar":
                if "embedded/agent-worker.jar" not in jar.namelist():
                    raise ValueError("SDK worker JAR is missing")
    return files


def unsigned_archive(stage: Path, version: str, output: Path) -> None:
    files = verify_stage(stage, version)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(output, "w:gz") as archive:
        for relative, source in files.items():
            archive.add(source, arcname=str(relative))


def run_gpg(home: Path, args: list[str], data: bytes | None = None) -> bytes:
    result = subprocess.run(
        ["gpg", "--homedir", str(home), "--batch", "--yes", *args],
        input=data, capture_output=True, check=False,
    )
    if result.returncode:
        raise ValueError(f"GPG command failed: {result.stderr.decode(errors='replace').strip()}")
    return result.stdout


def signed_bundle(stage: Path, version: str, output: Path) -> None:
    files = verify_stage(stage, version)
    encoded_key = os.environ["IFED_CENTRAL_GPG_PRIVATE_KEY_B64"]
    passphrase = os.environ["IFED_CENTRAL_GPG_PASSPHRASE"]
    fingerprint = os.environ["IFED_CENTRAL_GPG_FINGERPRINT"].replace(" ", "").upper()
    if not re.fullmatch(r"[0-9A-F]{40}", fingerprint):
        raise ValueError("Invalid expected GPG fingerprint")
    key = base64.b64decode("".join(encoded_key.split()), validate=True)
    with tempfile.TemporaryDirectory(prefix="ifed-central-gpg-") as directory:
        home = Path(directory)
        home.chmod(0o700)
        run_gpg(home, ["--import"], key)
        listing = run_gpg(home, ["--with-colons", "--list-secret-keys", fingerprint]).decode()
        fingerprints = [line.split(":")[9].upper() for line in listing.splitlines() if line.startswith("fpr:")]
        if fingerprint not in fingerprints:
            raise ValueError("Expected GPG signing key was not imported")
        entries: dict[str, bytes] = {}
        for relative, source in files.items():
            content = source.read_bytes()
            name = str(relative)
            entries[name] = content
            entries[name + ".md5"] = hashlib.md5(content).hexdigest().encode()
            entries[name + ".sha1"] = hashlib.sha1(content).hexdigest().encode()
            entries[name + ".sha256"] = hashlib.sha256(content).hexdigest().encode()
            signature = run_gpg(
                home,
                ["--pinentry-mode", "loopback", "--passphrase-fd", "0", "--local-user", fingerprint,
                 "--armor", "--detach-sign", "--output", "-", str(source)],
                (passphrase + "\n").encode(),
            )
            entries[name + ".asc"] = signature
            with tempfile.NamedTemporaryFile() as signature_file:
                signature_file.write(signature)
                signature_file.flush()
                run_gpg(home, ["--verify", signature_file.name, str(source)])
        output.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
            for name, content in sorted(entries.items()):
                archive.writestr(name, content)
    if output.stat().st_size >= 1_000_000_000:
        output.unlink()
        raise ValueError("Central bundle exceeds the 1 GB Portal limit")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=("verify", "archive", "sign"))
    parser.add_argument("stage", type=Path)
    parser.add_argument("version")
    parser.add_argument("output", type=Path, nargs="?")
    args = parser.parse_args()
    if args.command == "verify":
        verify_stage(args.stage, args.version)
    elif args.output is None:
        parser.error("output is required for archive or sign")
    elif args.command == "archive":
        unsigned_archive(args.stage, args.version, args.output)
    else:
        signed_bundle(args.stage, args.version, args.output)


if __name__ == "__main__":
    main()
