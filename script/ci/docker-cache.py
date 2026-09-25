#!/usr/bin/env python3
import json
import sys


def cache_overrides(compose):
    targets = {}
    for name, service in compose["services"].items():
        if "build" not in service:
            continue
        scope = f"ifed-ci-{name}-linux-amd64-v1"
        targets[name] = {
            "tags": [service.get("image") or f"{compose['name']}-{name}"],
            "platforms": ["linux/amd64"],
            "cache-from": [f"type=gha,version=2,scope={scope}"],
            "cache-to": [f"type=gha,version=2,scope={scope},mode=max,ignore-error=true"],
        }
    if not targets:
        raise ValueError("Compose configuration has no build targets")
    return {"target": targets}


if __name__ == "__main__":
    json.dump(cache_overrides(json.load(sys.stdin)), sys.stdout, indent=2)
    print()
