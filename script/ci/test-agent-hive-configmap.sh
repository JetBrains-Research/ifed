#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
chart="$root/agent/hive/helm"
args=(-f "$chart/defaults.yaml" --set-string image.tag=test --set replicas=1)

default=$(helm template agent-hive "$chart" "${args[@]}")
if grep -Fq 'IFED_HIVE_CONFIG' <<< "$default" || grep -Fq 'name: agent-config' <<< "$default"; then
  echo 'Default hive chart unexpectedly mounts external config' >&2
  exit 1
fi

configured=$(helm template agent-hive "$chart" "${args[@]}" --set-string agentConfig.existingConfigMap=sample-agents)
grep -Fq 'name: "sample-agents"' <<< "$configured"
grep -Fq 'key: agents.yaml' <<< "$configured"
grep -Fq 'path: agents.yaml' <<< "$configured"
grep -Fq 'name: IFED_HIVE_CONFIG' <<< "$configured"
grep -Fq 'value: /etc/ifed/agents.yaml' <<< "$configured"
grep -Fq 'mountPath: /etc/ifed' <<< "$configured"
grep -Fq 'readOnly: true' <<< "$configured"

if helm template agent-hive "$chart" "${args[@]}" \
  --set-string agentConfig.existingConfigMap=sample-agents \
  --set-string env.IFED_HIVE_CONFIG=/tmp/other >/dev/null 2>&1; then
  echo 'Hive chart accepted duplicate IFED_HIVE_CONFIG settings' >&2
  exit 1
fi
