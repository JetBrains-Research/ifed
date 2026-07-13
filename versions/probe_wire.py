#!/usr/bin/env python3
"""`./version` probe for a proto-wire contract: run its Gradle wireContract task, then wrap the emitted .proto
as a `wire` facet so cli.py classifies drift with `buf breaking` (not the structural differ).

Usage: probe_wire.py <gradle-task> <emitted-proto-path>
"""
import json
import subprocess
import sys

task, path = sys.argv[1], sys.argv[2]
r = subprocess.run(["./gradlew", "-q", task], capture_output=True, text=True)
if r.returncode != 0:
    raise SystemExit((r.stderr or r.stdout or "wireContract failed").strip().splitlines()[-1])
with open(path) as f:
    proto = f.read()
print(json.dumps({"wire": {"kind": "wire", "proto": proto}}, sort_keys=True))
