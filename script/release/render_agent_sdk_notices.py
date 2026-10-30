#!/usr/bin/env python3
import argparse
import hashlib
import json
import re
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
INVENTORY = ROOT / "agent/factory/licenses/agent-sdk-license-inventory.json"
EMBEDDED = ROOT / "agent/factory/licenses/agent-sdk-embedded-notices.txt"
LICENSES = ROOT / "agent/factory/licenses"
OUTPUT = ROOT / "agent/factory/THIRD_PARTY_NOTICES.txt"

SOURCE_MODULES = {
    "javax.annotation:javax.annotation-api",
    "ch.qos.logback:logback-classic",
    "ch.qos.logback:logback-core",
    "net.java.dev.jna:jna",
    "net.java.dev.jna:jna-platform",
}
SOURCES = {
    "javax.annotation:javax.annotation-api:1.3.2": ("javax.annotation-api", "CDDL 1.0"),
    "ch.qos.logback:logback-classic:1.5.26": ("logback-classic", "EPL 1.0"),
    "ch.qos.logback:logback-core:1.5.26": ("logback-core", "EPL 1.0"),
    "net.java.dev.jna:jna:5.5.0": ("JNA", "Apache-2.0"),
    "net.java.dev.jna:jna-platform:5.5.0": ("JNA Platform", "Apache-2.0"),
}


def source_hashes(text: str) -> dict[str, str]:
    return dict(re.findall(r"(?m)^([^\s]+\.txt)\n  SHA-256: ([0-9a-f]{64})\n  Source: https://[^\n]+\n", text))


def source_url(coordinate: str) -> str:
    group, artifact, version = coordinate.split(":")
    return f"https://repo.maven.apache.org/maven2/{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}-sources.jar"


def render() -> str:
    inventory = json.loads(INVENTORY.read_text())["artifacts"]
    if len(inventory) != 105:
        raise ValueError("SDK inventory changed; review both shaded JAR dependency graphs")
    covered = {coordinate for coordinate in inventory if ":".join(coordinate.split(":")[:2]) in SOURCE_MODULES}
    if covered != SOURCES.keys():
        raise ValueError(f"SDK source links need review; new: {sorted(covered - SOURCES.keys())}; removed: {sorted(SOURCES.keys() - covered)}")
    manifest = (LICENSES / "SOURCES.txt").read_text()
    hashes = source_hashes(manifest)
    files = {path.name: path for path in LICENSES.glob("*.txt") if path.name not in {"SOURCES.txt", "agent-sdk-embedded-notices.txt"}}
    if not files or hashes.keys() != files.keys():
        raise ValueError("SDK license files differ from SOURCES.txt")
    for name, path in files.items():
        if hashlib.sha256(path.read_bytes()).hexdigest() != hashes[name]:
            raise ValueError(f"SDK license hash mismatch: {name}")

    parts = [
        "Third-party notices for the IFED Agent SDK",
        "",
        "IFED is licensed under Apache-2.0; see META-INF/ifed/LICENSE in the JAR.",
        "This review covers the outer SDK JAR and its embedded agent-worker JAR.",
        "Their resolved dependency graphs are combined below. Some outer JAR runtime",
        "dependencies are supplied by the host; the worker JAR has its own shaded",
        "dependencies. The inventory conservatively records both graphs.",
        "",
        "Native entries include Netty transports, JNA, jffi, and IFED seccomp",
        "helpers. The seccomp helpers include musl; its copyright text is below.",
        "The JNA and jffi Apache-2.0 distribution options, javax.annotation-api",
        "CDDL 1.0 option, and Logback EPL 1.0 option are selected here.",
        "Exact-version covered source and selected source locations:",
    ]
    for coordinate, (name, license_name) in SOURCES.items():
        version = coordinate.rsplit(":", 1)[1]
        parts.extend((f"  {name} {version} ({license_name})", f"    {source_url(coordinate)}"))
    parts.extend(("", "Resolved runtime dependencies"))
    for coordinate, entry in sorted(inventory.items()):
        licenses = "; ".join(license_entry["name"] for license_entry in entry["licenses"])
        parts.append(f"  {coordinate} :: {licenses}")
    parts.extend(("", "Upstream license and notice sources", "", manifest.rstrip()))
    for name, path in sorted(files.items()):
        parts.extend(("", "=" * 72, name, "", path.read_text().strip()))
    embedded = EMBEDDED.read_text().strip().replace("\n=======\n", "\n =======\n")
    parts.extend(("", "=" * 72, "Notices extracted from input JARs before shading", "", embedded))
    return "\n".join(parts).rstrip() + "\n"


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    expected = render()
    if args.check:
        if not OUTPUT.is_file() or OUTPUT.read_text() != expected:
            raise SystemExit(f"Outdated {OUTPUT}; run {__file__}")
    else:
        OUTPUT.write_text(expected)


if __name__ == "__main__":
    main()
