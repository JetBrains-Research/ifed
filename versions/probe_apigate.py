#!/usr/bin/env python3
"""`./version` probe for `api-gate` — the API gateway route contract at api-gate/routing.yml.

api-gate is not a JVM module (it's Traefik dynamic config behind Docker), so this reads routing.yml directly.
The external contract is the router table: which path rule reaches which backend service. Each router is a
structural member — removing or retargeting a route breaks clients, adding one is additive; any other edit
(middlewares, backends, formatting) shows up as an impl-hash patch. Go-template control lines are dropped so
the static router table parses without a YAML dependency.
"""
import os
import re
import sys

_HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, _HERE)
import surface as S  # noqa: E402

ROUTING = os.path.join(os.path.dirname(_HERE), "api-gate", "routing.yml")


def routers(text: str) -> dict:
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
        if indent <= base:  # dedented back to a sibling of `routers:` -> section done
            break
        m = re.match(r"([\w-]+):\s*$", key)
        if indent == base + 2 and m:  # a router name
            cur = m.group(1)
            out[cur] = ["", ""]
        elif cur is not None:
            mm = re.match(r"(rule|service):\s*(.+?)\s*$", key)
            if mm:
                out[cur][0 if mm.group(1) == "rule" else 1] = mm.group(2).strip().strip('"')
    return {name: f"{rule} -> {svc}" for name, (rule, svc) in out.items()}


def main() -> int:
    if not os.path.exists(ROUTING):
        raise SystemExit(f"api-gate probe: no routing.yml at {ROUTING}")
    text = open(ROUTING).read()
    rs = routers(text)
    if not rs:
        raise SystemExit("api-gate probe: no routers found in routing.yml")
    S.emit({"routes": S.structural(rs), "impl": S.impl(S.sha12(text))})
    return 0


if __name__ == "__main__":
    sys.exit(main())
