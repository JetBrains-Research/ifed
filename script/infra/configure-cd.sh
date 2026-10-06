#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
source "$root/script/common/gcloud-account.sh"
ensure_gcloud_account
repository=JetBrains-Research/ifed
identities=$(terraform -chdir="$root/infra/cd" output -json identities)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
for environment in artifacts staging production publishing; do
  gh api --method PUT "repos/$repository/environments/$environment" \
    --input <(printf '%s' '{"wait_timer":0,"reviewers":[],"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}') > /dev/null
  policies=$(gh api "repos/$repository/environments/$environment/deployment-branch-policies")
  if ! jq -e '.branch_policies[] | select(.name == "main" and .type == "branch")' <<< "$policies" > /dev/null; then
    gh api --method POST "repos/$repository/environments/$environment/deployment-branch-policies" \
      -f name=main -f type=branch > /dev/null
  fi
  while IFS= read -r policy_id; do
    gh api --method DELETE "repos/$repository/environments/$environment/deployment-branch-policies/$policy_id" > /dev/null
  done < <(jq -r '.branch_policies[] | select(.name != "main" or .type != "branch") | .id' <<< "$policies")
  [[ "$environment" != publishing ]] || continue
  prefix=$(tr '[:lower:]' '[:upper:]' <<< "$environment")
  account=$(jq -r --arg e "$environment" '.[$e].account' <<< "$identities")
  provider=$(jq -r --arg e "$environment" '.[$e].provider' <<< "$identities")
  gh variable set "GCP_${prefix}_SERVICE_ACCOUNT_EMAIL" --env "$environment" --repo "$repository" --body "$account"
  gh variable set "GCP_${prefix}_WORKLOAD_IDENTITY_PROVIDER" --env "$environment" --repo "$repository" --body "$provider"
  [[ "$environment" != artifacts ]] || continue
  env=$([[ "$environment" == staging ]] && echo stgn || echo prod)
  KUBECONFIG="$work/kubeconfig" gcloud container clusters get-credentials "ifed-$env" \
    --project="$IFED_GCP_PROJECT" --zone=europe-west4-a --quiet
  KUBECONFIG="$work/kubeconfig" kubectl create clusterrolebinding "ifed-cd-$env" \
    --clusterrole=cluster-admin --user="$account" --dry-run=client -o yaml | \
    KUBECONFIG="$work/kubeconfig" kubectl apply -f -
done
