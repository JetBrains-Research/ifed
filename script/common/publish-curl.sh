#!/usr/bin/env bash

require_publish_token() (
  set +x
  if [[ -z "${FEDOR_PUBLISH_TOKEN:-}" ]]; then
    echo 'FEDOR_PUBLISH_TOKEN is not set' >&2
    return 1
  fi
  if [[ "$FEDOR_PUBLISH_TOKEN" == *$'\r'* || "$FEDOR_PUBLISH_TOKEN" == *$'\n'* ]]; then
    echo 'FEDOR_PUBLISH_TOKEN must not contain line breaks' >&2
    return 1
  fi
)

publish_curl() (
  set +x
  set -o pipefail
  require_publish_token || return 1
  printf 'Authorization: Bearer %s\n' "$FEDOR_PUBLISH_TOKEN" | (
    unset FEDOR_PUBLISH_TOKEN
    exec curl --header @- "$@"
  )
)
