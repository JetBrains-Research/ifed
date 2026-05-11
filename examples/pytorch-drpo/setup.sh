#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if [[ -f ref_model.pt ]]; then
  echo "ref_model.pt already exists"
  exit 0
fi

python=${IFED_PYTHON:-.venv/bin/python}
[[ -x "$python" ]] || python="$HOME/.ifed/pytorch/venv/bin/python"
"$python" .setup/make_ref_model.py
