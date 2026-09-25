# A federated stack for an example that drives itself: `ifed server` plus agents, in place of
# the one `ifed task run --server simulation` starts internally. Sourced, not run.
#
#   start_local_stack <work-dir> [agent-count] [datastore]
#
# On success $server holds the URL the server published; the caller's $PIDS collects the
# processes to kill. The population is /hive, as both callers submit there.

start_local_stack() {
  local work="$1" agents="${2:-2}" store="${3:-datastore.yaml}"
  local cli=(ifed)
  if [[ "${IFED_LOCAL_SDK:-}" != false ]]; then
    local repo jars
    repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
    jars=("$repo"/tool/build/libs/tool-*-all.jar)
    if [[ ${#jars[@]} -eq 1 && -f "${jars[0]}" ]]; then
      cli=(java -Djava.awt.headless=true -jar "${jars[0]}")
      echo "Using ifed CLI from ${jars[0]}"
    elif [[ "${IFED_LOCAL_SDK:-}" == true ]]; then
      echo "Local simulation requires one built CLI JAR in $repo/tool/build/libs." >&2
      echo "Build it with: ./gradlew :tool:shadowJar (from the repository root)." >&2
      return 1
    fi
  fi
  "${cli[@]}" server --port 0 --work-dir "$work/server" >"$work/server.log" 2>&1 &
  local server_pid=$!
  PIDS+=("$server_pid")
  local _ i
  for _ in $(seq 1 240); do
    server=$(sed -nE 's#^Server running at (http://[^ ]+)$#\1#p' "$work/server.log" | head -1)
    [[ -n "$server" ]] && break
    kill -0 "$server_pid" 2>/dev/null || { cat "$work/server.log" >&2; return 1; }
    sleep 0.5
  done
  [[ -n "$server" ]] || { cat "$work/server.log" >&2; return 1; }
  # `ifed agent` is a single agent, so the population's cardinality decides how many to start.
  for ((i = 1; i <= agents; i++)); do
    "${cli[@]}" agent "$store" --server "$server" --population "${IFED_POPULATION:-/hive}" >"$work/agent-$i.log" 2>&1 &
    PIDS+=($!)
  done
}
