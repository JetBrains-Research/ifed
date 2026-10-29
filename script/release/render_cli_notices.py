#!/usr/bin/env python3
import argparse
import hashlib
import json
import re
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
INVENTORY = ROOT / "docs/contributing/cli-license-inventory.json"
EMBEDDED = ROOT / "docs/contributing/cli-embedded-notices.txt"
LICENSES = ROOT / "tool/licenses"
OUTPUT = ROOT / "tool/THIRD_PARTY_NOTICES.txt"

CDDL_SOURCES = {
    "javax.annotation-api 1.3.2 (CDDL 1.0)": "https://repo.maven.apache.org/maven2/javax/annotation/javax.annotation-api/1.3.2/javax.annotation-api-1.3.2-sources.jar",
    "jersey-json 1.22.0 (CDDL 1.1)": "https://repo.maven.apache.org/maven2/com/github/pjfanning/jersey-json/1.22.0/jersey-json-1.22.0-sources.jar",
    "jersey-guice 1.19.4 (CDDL 1.1)": "https://repo.maven.apache.org/maven2/com/sun/jersey/contribs/jersey-guice/1.19.4/jersey-guice-1.19.4-sources.jar",
    "jaxb-impl 2.2.3-1 (CDDL 1.1)": "https://repo.maven.apache.org/maven2/com/sun/xml/bind/jaxb-impl/2.2.3-1/jaxb-impl-2.2.3-1-sources.jar",
    "jaxb-api 2.2.12 (CDDL 1.1)": "https://repo.maven.apache.org/maven2/javax/xml/bind/jaxb-api/2.2.12/jaxb-api-2.2.12-sources.jar",
    "jsp-api 2.1 (CDDL 1.0)": "https://repo.maven.apache.org/maven2/javax/servlet/jsp/jsp-api/2.1/jsp-api-2.1-sources.jar",
}

LOGBACK_SOURCES = {
    "logback-classic 1.5.26 (EPL 1.0)": "https://repo.maven.apache.org/maven2/ch/qos/logback/logback-classic/1.5.26/logback-classic-1.5.26-sources.jar",
    "logback-core 1.5.26 (EPL 1.0)": "https://repo.maven.apache.org/maven2/ch/qos/logback/logback-core/1.5.26/logback-core-1.5.26-sources.jar",
}


def source_hashes(text: str) -> dict[str, str]:
    return dict(re.findall(r"(?m)^([^\s]+\.txt)\n  SHA-256: ([0-9a-f]{64})\n  Source: https://[^\n]+\n", text))


def render() -> str:
    inventory = json.loads(INVENTORY.read_text())["artifacts"]
    if len(inventory) != 283:
        raise ValueError("CLI license inventory changed; review all resolved dependencies")
    manifest = (LICENSES / "SOURCES.txt").read_text()
    hashes = source_hashes(manifest)
    files = {path.name: path for path in LICENSES.glob("*.txt") if path.name != "SOURCES.txt"}
    if not files or hashes.keys() != files.keys():
        raise ValueError("CLI license files differ from SOURCES.txt")
    for name, path in files.items():
        if hashlib.sha256(path.read_bytes()).hexdigest() != hashes[name]:
            raise ValueError(f"CLI license hash mismatch: {name}")

    parts = [
        "Third-party notices for the IFED CLI",
        "",
        "IFED is licensed under Apache-2.0; see LICENSE in this archive.",
        "This notice covers the bundled CLI JAR, its native payloads, and both",
        "IFED PyTorch server bridges. The bridges and seccomp helpers are built",
        "from IFED source. Other native payloads are bundled by JNA, jffi,",
        "Netty, gRPC/BoringSSL, Jansi, LZ4, Snappy, zstd-jni, and Conscrypt; their",
        "upstream license and notice texts appear below.",
        "The Kotlin compiler's notice and its embedded LZ4 C library license",
        "are included below alongside the standalone native component texts.",
        "",
        "Distribution choices: CDDL 1.0 or 1.1 for the components listed",
        "below, EPL 1.0 for Logback, and Apache-2.0 for JNA and jffi.",
        "Exact-version covered source is available without authentication:",
    ]
    for name, url in CDDL_SOURCES.items():
        parts.extend((f"  {name}", f"    {url}"))
    for name, url in LOGBACK_SOURCES.items():
        parts.extend((f"  {name}", f"    {url}"))
    parts.extend((
        "",
        "The CDDL, EPL, and other upstream license texts below are provided",
        "with their source locations and SHA-256 values. The exact resolved",
        "runtime coordinates and their declared licenses follow.",
        "",
        "Resolved runtime dependencies",
    ))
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
