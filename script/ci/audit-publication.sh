#!/usr/bin/env bash
set -euo pipefail

if ! command -v gitleaks >/dev/null 2>&1; then
  echo 'Install gitleaks before running the publication audit.' >&2
  exit 2
fi

umask 077
report_dir="${1:-$(mktemp -d /tmp/ifed-publication-audit.XXXXXX)}"
mkdir -p "$report_dir"

status=0
gitleaks git --no-banner --redact=100 --log-level error \
  --report-format json --report-path "$report_dir/secrets.json" \
  --log-opts='--all' . || status=$?

if [[ -n "${IFED_PRIVATE_MARKERS_FILE:-}" ]]; then
  : > "$report_dir/current-private-paths.txt"
  : > "$report_dir/historical-private-paths.txt"
  while IFS= read -r marker || [[ -n "$marker" ]]; do
    [[ -z "$marker" || "$marker" == \#* ]] && continue
    git grep --cached -I -l -E -- "$marker" >> "$report_dir/current-private-paths.txt" || true
    git log --all --name-only --pretty=format: -G "$marker" -- . \
      >> "$report_dir/historical-private-paths.txt"
  done < "$IFED_PRIVATE_MARKERS_FILE"
  sort -u "$report_dir/current-private-paths.txt" -o "$report_dir/current-private-paths.txt"
  sort -u "$report_dir/historical-private-paths.txt" -o "$report_dir/historical-private-paths.txt"
  if [[ -s "$report_dir/current-private-paths.txt" || -s "$report_dir/historical-private-paths.txt" ]]; then
    status=1
  fi
fi

echo "Publication audit reports: $report_dir"
exit "$status"
