#!/usr/bin/env python3
import argparse
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[2]
REPORTS = (
    ROOT / "agent/factory/build/reports/agent-sdk-third-party-artifacts.tsv",
    ROOT / "engine/sandbox/agent/service/build/reports/agent-worker-third-party-artifacts.tsv",
)
INVENTORY = ROOT / "agent/factory/licenses/agent-sdk-license-inventory.json"
OUTPUT = ROOT / "agent/factory/licenses/agent-sdk-embedded-notices.txt"


def selected(name: str) -> bool:
    basename = name.rsplit("/", 1)[-1].upper()
    return not name.endswith("/") and not name.lower().endswith(".class") and (
        basename.startswith(("LICENSE", "NOTICE", "COPYING"))
        or basename.endswith(("-LICENSE", "-NOTICE"))
    )


def render(reports: tuple[Path, ...] = REPORTS, inventory_file: Path = INVENTORY) -> str:
    artifacts = json.loads(inventory_file.read_text())["artifacts"]
    collected: dict[str, tuple[str, set[tuple[str, str]]]] = {}
    seen = set()
    for report in reports:
        for line in report.read_text().splitlines():
            coordinate, path = line.split("\t", 1)
            if coordinate not in artifacts:
                raise ValueError(f"Unreviewed SDK artifact: {coordinate}")
            seen.add(coordinate)
            with ZipFile(path) as jar:
                for name in jar.namelist():
                    if not selected(name):
                        continue
                    lines = jar.read(name).decode("utf-8").replace("\r\n", "\n").replace("\r", "\n").splitlines()
                    content = "\n".join(line.rstrip() for line in lines).strip()
                    if not content:
                        continue
                    digest = hashlib.sha256(content.encode()).hexdigest()
                    if digest not in collected:
                        collected[digest] = (content, set())
                    collected[digest][1].add((coordinate, name))
    if seen != set(artifacts):
        raise ValueError(f"Missing SDK artifacts: {sorted(set(artifacts) - seen)}")
    parts = [
        "Embedded license and notice texts from IFED agent SDK and worker dependencies",
        "",
        "These texts were extracted from the resolved binary JARs before shading.",
        "They are evidence for the SDK redistribution review.",
        "",
    ]
    groups = sorted(collected.values(), key=lambda group: min(group[1]))
    for content, sources in groups:
        parts.append("=" * 72)
        for coordinate, name in sorted(sources):
            parts.append(f"{coordinate} :: {name}")
        parts.extend(("", content, ""))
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
        OUTPUT.parent.mkdir(parents=True, exist_ok=True)
        OUTPUT.write_text(expected)


if __name__ == "__main__":
    main()
