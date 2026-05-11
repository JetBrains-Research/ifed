#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if [[ -f ref_fc1.pt && -f ref_fc2.pt ]]; then
  echo "ref_fc1.pt and ref_fc2.pt already exist"
  exit 0
fi

python=${IFED_PYTHON:-.venv/bin/python}
[[ -x "$python" ]] || python="$HOME/.ifed/pytorch/venv/bin/python"
"$python" .setup/make_ref_model.py
