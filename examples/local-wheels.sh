# Where an example's ifed comes from, decided by target: a local one (test, simulation, docker)
# runs this checkout's build output, a remote one runs what is published, the way a consumer
# installs it — otherwise a developer checkout never exercises the packaged bridge at all.
# Sourced, not run; the caller has already cd'd into the example directory.
#
#   prepare_env <mode>

prepare_env() {
  local dist=../../engine/pytorch/python/dist
  local bridge=../../engine/pytorch/agent/build/native-libs
  local sync=() pkg

  case "$1" in
    test | simulation | docker) ;;
    *)  # A lock, a find-links dir or a bridge path pointing into this checkout would keep
        # serving it here, which is the whole thing a remote target is meant to prove wrong.
        if grep -q 'engine/pytorch/python/dist' uv.lock 2>/dev/null; then rm -f uv.lock; fi
        unset UV_FIND_LINKS IFED_BRIDGE_PATH
        # An earlier local run left same-version local wheels behind, and uv keeps a package
        # it already has at that version.
        uv sync --reinstall-package ifed-sdk --reinstall-package ifed-server-abi \
                --reinstall-package ifed-agent-abi
        return ;;
  esac

  # Simulated agents and the compile step need the bridge from this checkout when there is one:
  # a published bridge has a different hash, and FEDERATE would stall instead of failing.
  if [[ -z "${IFED_BRIDGE_PATH:-}" && -d "$bridge" ]]; then
    export IFED_BRIDGE_PATH="$(cd "$bridge" && pwd)"
  fi
  # `ifed agent` takes the bridge override only in dev mode.

  if ls "$dist"/ifed_sdk-*.whl >/dev/null 2>&1; then
    echo "Using ifed wheels from $dist"
    export UV_FIND_LINKS="$dist"
    # A lock resolved against the registry pins the local build away, so drop it.
    grep -q 'engine/pytorch/python/dist' uv.lock 2>/dev/null || rm -f uv.lock
    # A rebuilt wheel keeps its version, and uv skips a package it already has at that version.
    # Names not in this project are ignored, so the whole dist can be listed.
    while read -r pkg; do sync+=(--reinstall-package "$pkg"); done < <(
      ls "$dist"/*.whl | sed -E 's#.*/([a-z0-9_]+)-[0-9].*#\1#' | tr '_' '-' | sort -u
    )
  fi
  uv sync ${sync+"${sync[@]}"}
}
