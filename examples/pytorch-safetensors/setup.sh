#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

# `uv run` creates the task .venv (uv sync) on first use, so this is
# self-contained — no prior `ifed task run` needed to generate the data.
uv run python _create_data.py
