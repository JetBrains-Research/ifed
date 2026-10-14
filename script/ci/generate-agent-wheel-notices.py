#!/usr/bin/env python3
"""Generate the license bundle shipped with the native agent ABI wheel."""

import argparse
import json
import re
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
RUST = ROOT / "engine/pytorch/agent/src/main/rust/Cargo.toml"
OUTPUT = ROOT / "engine/pytorch/python/abi/agent/THIRD_PARTY_NOTICES.txt"
JSON_LICENSE = ROOT / "engine/pytorch/python/abi/agent/licenses/nlohmann-json-3.11.3.LICENSE.MIT"
TARGETS = ("aarch64-apple-darwin", "x86_64-unknown-linux-gnu")


def cargo(*args):
    return subprocess.check_output(["cargo", *args, "--manifest-path", str(RUST), "--locked"], text=True)


def packages():
    metadata = json.loads(cargo("metadata", "--format-version", "1"))
    by_name_version = {(p["name"], p["version"]): p for p in metadata["packages"]}
    selected = set()
    for target in TARGETS:
        tree = cargo("tree", "--target", target, "--edges", "normal", "--prefix", "none", "--format", "{p}")
        for line in tree.splitlines():
            match = re.match(r"([^ ]+) v([^ ]+)", line)
            if match and match.group(1) != "ifed-tokenizers":
                selected.add((match.group(1), match.group(2)))
    return [by_name_version[key] for key in sorted(selected)]


def license_files(package):
    root = Path(package["manifest_path"]).parent
    mit = root / "LICENSE-MIT"
    if mit.is_file():
        files = [mit]
    else:
        files = [root / name for name in ("LICENSE", "LICENSE.md", "LICENSE-APACHE") if (root / name).is_file()]
        if not files:
            raise RuntimeError(f"No license text for {package['name']} {package['version']}")
        files = files[:1]
    if package["name"] == "unicode-ident":
        files.append(root / "LICENSE-UNICODE")
    if package["name"] == "onig_sys":
        files.append(root / "oniguruma/COPYING")
    return files


def clean_text(path):
    return "\n".join(line.rstrip() for line in path.read_text().splitlines()).rstrip()


def render():
    sections = [
        "Third-party notices for ifed-agent-abi native bridge\n",
        "The wheel embeds nlohmann/json and the Rust tokenizer dependency graph. "
        "PyTorch is installed as a separate Python dependency.\n",
        "nlohmann/json 3.11.3 — MIT\n" + clean_text(JSON_LICENSE) + "\n",
    ]
    for package in packages():
        files = license_files(package)
        sections.append(
            f"{package['name']} {package['version']} — {package['license']}\n"
            + "\n\n".join(f"[{path.name}]\n{clean_text(path)}" for path in files)
            + "\n"
        )
    return "\n".join(sections)


def main():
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
