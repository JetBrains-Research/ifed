#!/usr/bin/env python3
import json
import sys
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


def check(resolved: Path, reviewed: Path) -> None:
    coordinates = resolved.read_text().splitlines()
    if not coordinates or len(coordinates) != len(set(coordinates)):
        raise ValueError("Invalid resolved agent-hive dependency inventory")
    inventory = json.loads(reviewed.read_text())
    if inventory.get("format") != 1 or not isinstance(inventory.get("artifacts"), dict):
        raise ValueError("Invalid reviewed agent-hive dependency inventory")
    artifacts = inventory["artifacts"]
    missing = sorted(set(coordinates) - artifacts.keys())
    stale = sorted(artifacts.keys() - set(coordinates))
    if missing or stale:
        raise ValueError(f"agent-hive dependency review is out of date; new: {missing}; removed: {stale}")
    unresolved = sorted(
        coordinate for coordinate, entry in artifacts.items()
        if not isinstance(entry, dict) or not entry.get("licenses") or not entry.get("evidence")
    )
    if unresolved:
        raise ValueError(f"agent-hive dependency license evidence is missing: {unresolved}")


if __name__ == "__main__":
    try:
        check(
            Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "agent/hive/build/reports/agent-hive-third-party-runtime.txt",
            Path(sys.argv[2]) if len(sys.argv) > 2 else ROOT / "agent/hive/licenses/agent-hive-license-inventory.json",
        )
    except (IndexError, OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
