#!/usr/bin/env python3
"""Generate /tmp/requirements.txt from /tmp/catalog.json's .pytorch section.

Validates each name and version against strict regex to prevent injection of
pip flags (e.g. --extra-index-url) via crafted catalog entries.
"""
import json
import re
import sys

NAME = re.compile(r'^[A-Za-z0-9._-]+$')
VER = re.compile(r'^[A-Za-z0-9._+!-]+$')

with open('/tmp/catalog.json') as f:
    data = json.load(f)['pytorch']

with open('/tmp/requirements.txt', 'w') as f:
    for k, v in data.items():
        if not NAME.fullmatch(k) or not VER.fullmatch(v):
            sys.exit(f'Invalid catalog entry: {k!r}={v!r}')
        f.write(f'{k}=={v}\n')
