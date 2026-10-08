# Sourced from an example directory; IFED_LOCAL_SDK overrides target defaults.

prepare_env() {
  local dist=../../engine/pytorch/python/dist
  local bridge=../../engine/pytorch/agent/build/native-libs
  local sync=() pkg use_local

  case "${IFED_LOCAL_SDK:-}" in
    true | false) use_local="$IFED_LOCAL_SDK" ;;
    "")
      case "$1" in
        test | simulation | docker) use_local=true ;;
        *) use_local=false ;;
      esac ;;
    *) echo "IFED_LOCAL_SDK must be true or false." >&2; return 1 ;;
  esac

  if [[ "$use_local" == false ]]; then
    if [[ "$1" == stgn && -n "${IFED_CANDIDATE_WHEELS:-}" ]]; then
      export UV_FIND_LINKS="$IFED_CANDIDATE_WHEELS"
      rm -f uv.lock
    else
      if grep -q 'engine/pytorch/python/dist' uv.lock 2>/dev/null; then rm -f uv.lock; fi
      unset UV_FIND_LINKS
    fi
    unset IFED_BRIDGE_PATH
    # Reinstall same-version packages left by a previous local run.
    uv sync --quiet --reinstall-package ifed-sdk --reinstall-package ifed-server-abi \
            --reinstall-package ifed-agent-abi
    return
  fi

  if [[ "${IFED_LOCAL_SDK:-}" == true ]]; then
    local version wheel
    version=$(cat ../../engine/pytorch/python/VERSION)
    wheel="$dist/ifed_sdk-$version-py3-none-any.whl"
    if [[ ! -f "$wheel" ]]; then
      echo "Local SDK wheel missing: $wheel" >&2
      echo "Build it with: make -C ../../engine/pytorch/python wheels-pure" >&2
      return 1
    fi
  fi

  # Simulated agents and the compile step need the bridge from this checkout when there is one:
  # a published bridge has a different hash, and FEDERATE would stall instead of failing.
  if [[ -z "${IFED_BRIDGE_PATH:-}" && -d "$bridge" ]]; then
    export IFED_BRIDGE_PATH="$(cd "$bridge" && pwd)"
  fi

  if ls "$dist"/ifed_sdk-*.whl >/dev/null 2>&1; then
    echo "Using ifed wheels from $dist"
    export UV_FIND_LINKS="$dist"
    # A lock resolved against the registry pins the local build away, so drop it.
    if [[ "${IFED_LOCAL_SDK:-}" == true ]] || ! grep -q 'engine/pytorch/python/dist' uv.lock 2>/dev/null; then
      rm -f uv.lock
    fi
    # A rebuilt wheel keeps its version, and uv skips a package it already has at that version.
    # Names not in this project are ignored, so the whole dist can be listed.
    while read -r pkg; do sync+=(--reinstall-package "$pkg"); done < <(
      ls "$dist"/*.whl | sed -E 's#.*/([a-z0-9_]+)-[0-9].*#\1#' | tr '_' '-' | sort -u
    )
  fi
  uv sync --quiet ${sync+"${sync[@]}"}
}
