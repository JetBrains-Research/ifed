#!/usr/bin/env python3
import json
import sys
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
REPORTS = (
    ROOT / "agent/factory/build/reports/agent-sdk-third-party-runtime.txt",
    ROOT / "engine/sandbox/agent/service/build/reports/agent-worker-third-party-runtime.txt",
)
INVENTORY = ROOT / "agent/factory/licenses/agent-sdk-license-inventory.json"


def check(reports: tuple[Path, ...] = REPORTS, reviewed: Path = INVENTORY) -> None:
    resolved = set()
    for report in reports:
        coordinates = report.read_text().splitlines()
        if not coordinates or len(coordinates) != len(set(coordinates)):
            raise ValueError(f"Invalid SDK dependency report: {report}")
        resolved.update(coordinates)
    inventory = json.loads(reviewed.read_text())
    if inventory.get("format") != 1 or not isinstance(inventory.get("artifacts"), dict):
        raise ValueError("Invalid reviewed SDK dependency inventory")
    artifacts = inventory["artifacts"]
    missing = sorted(resolved - artifacts.keys())
    stale = sorted(artifacts.keys() - resolved)
    if missing or stale:
        raise ValueError(f"SDK dependency review is out of date; new: {missing}; removed: {stale}")
    unresolved = sorted(
        coordinate for coordinate, entry in artifacts.items()
        if not isinstance(entry, dict) or not entry.get("licenses") or not entry.get("evidence")
    )
    if unresolved:
        raise ValueError(f"SDK dependency license evidence is missing: {unresolved}")


if __name__ == "__main__":
    try:
        check()
    except (OSError, ValueError) as error:
        sys.exit(str(error))
