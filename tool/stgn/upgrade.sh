#!/bin/bash
set -euo pipefail

# CD hands every deploy script the run's image tag; the CLI is named by its own jar hash instead.
cd "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../.."
exec ./tool/deploy.sh stgn --no-deps
