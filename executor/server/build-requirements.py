#!/usr/bin/env python3
"""Generate /tmp/requirements.txt from the engine's pyproject.toml dependencies.

Validates each name against strict regex to prevent injection of
pip flags (e.g. --extra-index-url) via crafted dependency entries.
"""
import re
import sys
import tomllib

NAME = re.compile(r'^[A-Za-z0-9._-]+$')
CONSTRAINT = re.compile(r'^[A-Za-z0-9._+!><=,\s-]+$')

with open('/tmp/pyproject.toml', 'rb') as f:
    data = tomllib.load(f)

deps = data.get('project', {}).get('dependencies', [])

with open('/tmp/requirements.txt', 'w') as f:
    for raw in deps:
        for op in ('==', '>=', '<=', '!=', '~='):
            idx = raw.find(op)
            if idx >= 0:
                break
        else:
            sys.exit(f'Dependency must have a version constraint: {raw!r}')
        k = raw[:idx].strip()
        v = raw[idx:].strip()
        if not NAME.fullmatch(k) or not CONSTRAINT.fullmatch(v):
            sys.exit(f'Invalid dependency entry: {k!r} {v!r}')
        f.write(f'{k}{v}\n')
