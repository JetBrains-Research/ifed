#!/usr/bin/env python3
import hashlib
import re
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2] / "agent/hive/licenses"
entries = re.findall(
    r"(?m)^([^\s]+\.txt)\n  SHA-256: ([0-9a-f]{64})\n  Source: (https://\S+)$",
    (ROOT / "SOURCES.txt").read_text(),
)
listed = {name for name, _, _ in entries}
files = {str(path.relative_to(ROOT)) for path in ROOT.rglob("*.txt")}
files -= {"SOURCES.txt", "agent-hive-embedded-notices.txt"}
if not entries or len(listed) != len(entries) or listed != files:
    raise SystemExit(f"Agent hive license source list differs from files: {sorted(files ^ listed)}")
for name, expected, _ in entries:
    actual = hashlib.sha256((ROOT / name).read_bytes()).hexdigest()
    if actual != expected:
        raise SystemExit(f"Agent hive license text changed: {name}")
