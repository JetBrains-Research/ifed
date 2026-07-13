#!/usr/bin/env python3
"""`./version` probe for the api-gate component — owned here, beside the routing.yml it describes (the versioning
engine only references it). Emits the surface.json shape: the router table (path rule -> backend service) as a
structural facet (retarget/remove a route = breaking, add = additive) + an impl-hash of the whole file (any other
edit = patch). Dependency-free (stdlib only); Go-template control lines are stripped so the static table parses
without a YAML dependency. Run from the repo root: `python3 api-gate/version-probe.py`.
"""
import hashlib
import json
import os
import re
import sys

ROUTING = os.path.join(os.path.dirname(os.path.abspath(__file__)), "routing.yml")


def routers(text):
    """router name -> 'rule -> service', from the `http.routers` block (indentation-scoped)."""
    lines = [ln for ln in text.splitlines() if not ln.lstrip().startswith("{{")]  # drop {{- if }}/{{- end }}
    out, in_routers, base, cur = {}, False, None, None
    for ln in lines:
        if not ln.strip() or ln.lstrip().startswith("#"):
            continue
        indent, key = len(ln) - len(ln.lstrip()), ln.strip()
        if not in_routers:
            if re.match(r"routers:\s*$", key):
                in_routers, base = True, indent
            continue
        if indent <= base:  # dedented to a sibling of `routers:` -> section done
            break
        m = re.match(r"([\w-]+):\s*$", key)
        if indent == base + 2 and m:
            cur = m.group(1)
            out[cur] = ["", ""]
        elif cur is not None:
            mm = re.match(r"(rule|service):\s*(.+?)\s*$", key)
            if mm:
                out[cur][0 if mm.group(1) == "rule" else 1] = mm.group(2).strip().strip('"')
    return {name: f"{rule} -> {svc}" for name, (rule, svc) in out.items()}


def main():
    if not os.path.exists(ROUTING):
        raise SystemExit(f"api-gate probe: no routing.yml at {ROUTING}")
    text = open(ROUTING).read()
    rs = routers(text)
    if not rs:
        raise SystemExit("api-gate probe: no routers found in routing.yml")
    surface = {
        "routes": {"kind": "structural", "members": {k: {"type": v, "required": False} for k, v in sorted(rs.items())}},
        "impl": {"kind": "impl", "hash": hashlib.sha256(text.encode()).hexdigest()[:12]},
    }
    print(json.dumps(surface, sort_keys=True, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
