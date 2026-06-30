#!/bin/sh
# Set up cgroup v2 delegation for sandbox worker isolation.
# Moves the supervisor JVM into ".../workers/supervisor" and creates per-worker
# cgroups as its siblings under "workers". A worker (uid 65534) can then migrate
# itself into its cgroup because the common ancestor it shares with the
# supervisor — "workers" — is delegated (writable) to that uid.
# Runs as root; drops to nobody (UID 65534) before exec-ing the JVM.

# setpriv (util-linux) is required for the delegation self-test and to drop from
# root to nobody before starting the JVM.
if ! command -v setpriv >/dev/null 2>&1; then
  echo "error: setpriv not found; refusing to run as root" >&2
  exit 1
fi

setup_cgroup_delegation() {
  # Check cgroup v2 availability
  if [ ! -f /sys/fs/cgroup/cgroup.controllers ]; then
    return
  fi

  # Find our cgroup
  self_cgroup=$(grep '^0::' /proc/self/cgroup 2>/dev/null | cut -d: -f3)
  if [ -z "$self_cgroup" ]; then
    return
  fi

  cgroup_dir="/sys/fs/cgroup$(echo "$self_cgroup" | sed 's|^/*|/|')"
  if [ ! -d "$cgroup_dir" ]; then
    return
  fi

  # Check required controllers (word-boundary matching to avoid e.g. "cpu" matching "cpuset")
  available=$(cat "$cgroup_dir/cgroup.controllers" 2>/dev/null || echo "")
  for ctrl in memory cpu pids; do
    case " $available " in
      *" $ctrl "*) ;;
      *) return ;;
    esac
  done

  # Kubernetes mounts /sys/fs/cgroup read-only; remount rw (requires SYS_ADMIN).
  mount -o remount,rw /sys/fs/cgroup 2>/dev/null

  workers_dir="$cgroup_dir/workers"
  supervisor_dir="$workers_dir/supervisor"
  mkdir -p "$supervisor_dir" 2>/dev/null || return

  # Move all processes into workers/supervisor, leaving cgroup_dir and workers
  # without member processes so both can enable controllers. Retry up to 3 times
  # to handle the TOCTOU race where a process forks between reading cgroup.procs
  # and writing subtree_control (cgroup v2 "no internal processes" constraint).
  attempt=0
  while [ "$attempt" -lt 3 ]; do
    while read -r pid; do
      [ -n "$pid" ] && echo "$pid" > "$supervisor_dir/cgroup.procs" 2>/dev/null || true
    done < "$cgroup_dir/cgroup.procs"

    if echo "+memory +cpu +pids" > "$cgroup_dir/cgroup.subtree_control" 2>/dev/null \
       && echo "+memory +cpu +pids" > "$workers_dir/cgroup.subtree_control" 2>/dev/null; then
      # Delegate the workers subtree to the worker uid: it owns the directory
      # (to create per-worker cgroups) and cgroup.procs (the common ancestor the
      # kernel checks when a worker migrates itself into its cgroup).
      chown 65534:65534 "$workers_dir" "$workers_dir/cgroup.procs" \
        "$workers_dir/cgroup.subtree_control" "$workers_dir/cgroup.threads" 2>/dev/null

      verify_worker_cgroup_join
      echo "cgroup v2 delegation configured at $workers_dir"
      return
    fi
    attempt=$((attempt + 1))
    sleep 0.1
  done

  echo "warning: failed to enable cgroup controllers at $cgroup_dir after $attempt attempts" >&2
  # Move processes back and clean up
  while read -r pid; do
    [ -n "$pid" ] && echo "$pid" > "$cgroup_dir/cgroup.procs" 2>/dev/null || true
  done < "$supervisor_dir/cgroup.procs"
  rmdir "$supervisor_dir" "$workers_dir" 2>/dev/null || true
}

# Replicate the real worker path as uid 65534 (create a per-worker cgroup, write
# its limits, join it) and refuse to start if it fails — silent failure here means
# per-worker caps are not enforced.
verify_worker_cgroup_join() {
  test_dir="$workers_dir/ifed-selftest"
  setpriv --reuid=65534 --regid=65534 --clear-groups -- /bin/sh -c '
    mkdir "$1" 2>/dev/null || exit 11
    echo max > "$1/memory.max" 2>/dev/null || exit 13
    echo max > "$1/pids.max" 2>/dev/null || exit 14
    echo "max 100000" > "$1/cpu.max" 2>/dev/null || exit 15
    echo $$ > "$1/cgroup.procs" 2>/dev/null || exit 12
  ' sh "$test_dir"
  rc=$?
  rmdir "$test_dir" 2>/dev/null || true
  if [ "$rc" -ne 0 ]; then
    echo "FATAL: cgroup delegation self-test failed (code $rc) at $workers_dir; per-worker resource limits would not be enforced" >&2
    exit 1
  fi
}

setup_cgroup_delegation

# Drop from root to nobody (65534) before starting the JVM.
exec setpriv --reuid=65534 --regid=65534 --clear-groups --no-new-privs --inh-caps=-all -- "$@"
