#!/usr/bin/env bash
# The plan imports a workspace member (iris_shared), which resolves as an ordinary import
# only once uv has installed the members editable. A bare `uv sync` here installs nothing:
# the workspace root declares no dependencies and is not itself a package.
set -uo pipefail
cd "$(dirname "$0")"
uv sync --all-packages >/dev/null 2>&1
