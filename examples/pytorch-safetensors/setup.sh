#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

VENV_PYTHON="$HOME/.ifed/pytorch/venv/bin/python3"

if [[ ! -x "$VENV_PYTHON" ]]; then
  echo "Error: IFED PyTorch venv not found at $VENV_PYTHON"
  echo "Run 'ifed task test .' on any PyTorch example first to bootstrap the venv."
  exit 1
fi

"$VENV_PYTHON" create_data.py
