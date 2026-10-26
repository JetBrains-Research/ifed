#!/usr/bin/env python3
import argparse
import hashlib
import importlib.metadata
import json
from pathlib import Path


def snapshot() -> dict:
    packages = {}
    for distribution in importlib.metadata.distributions():
        name = distribution.metadata["Name"].lower().replace("_", "-")
        files = {}
        for file in distribution.files or []:
            parts = Path(str(file)).parts
            basename = parts[-1].upper()
            if "licenses" not in parts and not basename.startswith(("LICENSE", "NOTICE", "COPYING")):
                continue
            source = Path(distribution.locate_file(file))
            if source.is_file():
                files[str(file)] = hashlib.sha256(source.read_bytes()).hexdigest()
        packages[name] = {"version": distribution.version, "licenseFiles": dict(sorted(files.items()))}
    return {"format": 1, "packages": dict(sorted(packages.items()))}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("reviewed", type=Path)
    parser.add_argument("--snapshot", action="store_true")
    args = parser.parse_args()
    actual = snapshot()
    if args.snapshot:
        print(json.dumps(actual, indent=2))
        return
    reviewed = json.loads(args.reviewed.read_text())
    if reviewed.get("format") != 1 or reviewed.get("packages") != actual["packages"]:
        raise SystemExit("Executor Python dependency or license files differ from the reviewed inventory")
    missing = [name for name, package in actual["packages"].items() if not package["licenseFiles"]]
    if missing:
        raise SystemExit(f"Executor Python wheel license files are missing: {missing}")


if __name__ == "__main__":
    main()
