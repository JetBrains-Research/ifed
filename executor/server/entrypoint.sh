#!/bin/sh
# Set up cgroup v2 delegation for sandbox worker isolation.
# Creates an "init" child cgroup and moves all processes there,
# allowing the parent to delegate controllers to per-worker cgroups.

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

  # Check required controllers
  available=$(cat "$cgroup_dir/cgroup.controllers" 2>/dev/null || echo "")
  for ctrl in memory cpu pids; do
    case "$available" in
      *"$ctrl"*) ;;
      *) return ;;
    esac
  done

  # Create init child cgroup
  init_dir="$cgroup_dir/init"
  mkdir -p "$init_dir" 2>/dev/null || return

  # Move all processes from parent to init (no-internal-process constraint)
  while read -r pid; do
    [ -n "$pid" ] && echo "$pid" > "$init_dir/cgroup.procs" 2>/dev/null || true
  done < "$cgroup_dir/cgroup.procs"

  # Enable controllers on parent
  if echo "+memory +cpu +pids" > "$cgroup_dir/cgroup.subtree_control" 2>/dev/null; then
    echo "cgroup v2 delegation configured at $cgroup_dir" >&2
  else
    echo "warning: failed to enable cgroup controllers at $cgroup_dir" >&2
    # Move processes back and clean up
    while read -r pid; do
      [ -n "$pid" ] && echo "$pid" > "$cgroup_dir/cgroup.procs" 2>/dev/null || true
    done < "$init_dir/cgroup.procs"
    rmdir "$init_dir" 2>/dev/null || true
  fi
}

setup_cgroup_delegation
exec "$@"
