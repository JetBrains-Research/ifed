#!/bin/sh
# Set up cgroup v2 delegation for sandbox worker isolation.
# Creates an "init" child cgroup and moves all processes there,
# allowing the parent to delegate controllers to per-worker cgroups.
# Runs as root; drops to nobody (UID 65534) before exec-ing the JVM.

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

  # Create init child cgroup
  init_dir="$cgroup_dir/init"
  mkdir -p "$init_dir" 2>/dev/null || return

  # Move all processes from parent to init and enable controllers.
  # Retry up to 3 times to handle TOCTOU race: a process may fork between
  # reading cgroup.procs and writing subtree_control, violating the
  # cgroup v2 "no internal processes" constraint.
  attempt=0
  while [ "$attempt" -lt 3 ]; do
    while read -r pid; do
      [ -n "$pid" ] && echo "$pid" > "$init_dir/cgroup.procs" 2>/dev/null || true
    done < "$cgroup_dir/cgroup.procs"

    if echo "+memory +cpu +pids" > "$cgroup_dir/cgroup.subtree_control" 2>/dev/null; then
      echo "cgroup v2 delegation configured at $cgroup_dir" >&2
      return
    fi
    attempt=$((attempt + 1))
    sleep 0.1
  done

  echo "warning: failed to enable cgroup controllers at $cgroup_dir after $attempt attempts" >&2
  # Move processes back and clean up
  while read -r pid; do
    [ -n "$pid" ] && echo "$pid" > "$cgroup_dir/cgroup.procs" 2>/dev/null || true
  done < "$init_dir/cgroup.procs"
  rmdir "$init_dir" 2>/dev/null || true
}

setup_cgroup_delegation

# Drop from root to nobody (65534) before starting the JVM.
# setpriv is provided by util-linux (installed in the Dockerfile).
if ! command -v setpriv >/dev/null 2>&1; then
  echo "error: setpriv not found; refusing to run as root" >&2
  exit 1
fi
exec setpriv --reuid=65534 --regid=65534 --clear-groups --no-new-privs --inh-caps=-all -- "$@"
