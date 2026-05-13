#!/usr/bin/env python3
"""Generate /tmp/requirements.txt from the engine's pyproject.toml dependencies.

Validates each name and version against strict regex to prevent injection of
pip flags (e.g. --extra-index-url) via crafted dependency entries.
"""
import re
import sys
import tomllib

NAME = re.compile(r'^[A-Za-z0-9._-]+$')
VER = re.compile(r'^[A-Za-z0-9._+!-]+$')

with open('/tmp/pyproject.toml', 'rb') as f:
    data = tomllib.load(f)

deps = data.get('project', {}).get('dependencies', [])

with open('/tmp/requirements.txt', 'w') as f:
    for raw in deps:
        idx = raw.find('==')
        if idx < 0:
            sys.exit(f'Dependency must be pinned with ==: {raw!r}')
        k = raw[:idx].strip()
        v = raw[idx + 2:].strip()
        if not NAME.fullmatch(k) or not VER.fullmatch(v):
            sys.exit(f'Invalid dependency entry: {k!r}={v!r}')
        f.write(f'{k}=={v}\n')
