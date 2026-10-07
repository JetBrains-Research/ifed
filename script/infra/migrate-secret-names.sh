#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
source "$root/script/common/gcloud-account.sh"
ensure_gcloud_account
work=$(mktemp -d)
chmod 700 "$work"
trap 'rm -rf "$work"' EXIT
umask 077
for env in stgn prod; do
  for component in temporal-postgres-password grafana-admin; do
    old="$env-$component"
    new="ifed-$old"
    gcloud secrets versions access latest --project="$IFED_GCP_PROJECT" --secret="$old" --out-file="$work/old"
    gcloud secrets get-iam-policy "$old" --project="$IFED_GCP_PROJECT" --format=json > "$work/policy"
    existing=$(gcloud secrets list --project="$IFED_GCP_PROJECT" --filter="name:$new" --format='value(name)')
    if [[ -z "$existing" ]]; then
      gcloud secrets create "$new" --project="$IFED_GCP_PROJECT" --replication-policy=automatic
    fi
    versions=$(gcloud secrets versions list "$new" --project="$IFED_GCP_PROJECT" --filter=state:ENABLED --format='value(name)')
    if [[ -n "$versions" ]]; then
      gcloud secrets versions access latest --project="$IFED_GCP_PROJECT" --secret="$new" --out-file="$work/new"
      cmp -s "$work/old" "$work/new" || { echo "$new already has a different payload; migration stopped" >&2; exit 1; }
    else
      gcloud secrets versions add "$new" --project="$IFED_GCP_PROJECT" --data-file="$work/old"
    fi
    gcloud secrets get-iam-policy "$new" --project="$IFED_GCP_PROJECT" --format=json > "$work/current-policy"
    python3 - "$work/policy" "$work/current-policy" > "$work/merged-policy" <<'PYTHON'
import json, sys
legacy, current = [json.load(open(path)) for path in sys.argv[1:]]
bindings = current.setdefault('bindings', [])
for old in legacy.get('bindings', []):
    matching = next((binding for binding in bindings
                     if binding['role'] == old['role'] and binding.get('condition') == old.get('condition')), None)
    if matching is None:
        bindings.append(old)
    else:
        matching['members'] = sorted(set(matching['members']) | set(old['members']))
current['version'] = max(legacy.get('version', 1), current.get('version', 1))
print(json.dumps(current))
PYTHON
    gcloud secrets set-iam-policy "$new" "$work/merged-policy" --project="$IFED_GCP_PROJECT"
    gcloud secrets versions access latest --project="$IFED_GCP_PROJECT" --secret="$new" --out-file="$work/new"
    cmp "$work/old" "$work/new"
    rm -f "$work/old" "$work/new" "$work/policy" "$work/current-policy" "$work/merged-policy"
    echo "Verified $new; retained $old"
  done
done
