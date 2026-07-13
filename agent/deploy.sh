#!/bin/bash
if (set -o | grep -q pipefail); then
  set -o pipefail
fi

set -euo pipefail

cry() { echo "$0: $*" >&2; }
die() { cry "$*"; exit 24; }

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(realpath "$SCRIPT_DIR/..")
REPO_URL="https://packages.jetbrains.team/maven/p/ij/intellij-dependencies"

# Check for required credentials
check_credentials() {
  if [[ -n "${SPACE_MAVEN_USERNAME:-}" ]] && [[ -n "${SPACE_MAVEN_PASSWORD:-}" ]]; then
    echo "Using credentials from environment variables"
    return 0
  fi

  if [[ -f "$HOME/.gradle/gradle.properties" ]]; then
    if grep -q 'space.maven.username' "$HOME/.gradle/gradle.properties" 2>/dev/null && \
       grep -q 'space.maven.password' "$HOME/.gradle/gradle.properties" 2>/dev/null; then
      echo "Using credentials from gradle.properties"
      return 0
    fi
  fi

  die "Maven credentials not found. Set SPACE_MAVEN_USERNAME and SPACE_MAVEN_PASSWORD environment variables or add them to ~/.gradle/gradle.properties"
}

# Get version from the derived snapshot (versions/agent-sdk.json), written by ./version
get_version() {
  local version
  version=$(python3 -c "import json; print(json.load(open('$SCRIPT_DIR/../versions/agent-sdk.json'))['version'])" 2>/dev/null | tr -d '[:space:]')
  if [[ -z "$version" ]]; then
    die "Failed to determine agent-sdk version from versions/agent-sdk.json (run ./version to seed)"
  fi
  echo "$version"
}

# True if this version is already published to the Maven repo (idempotent deploy).
already_published() {
  local version="$1"
  local url="$REPO_URL/org/jetbrains/ifed/agent/factory/agent-factory/${version}/agent-factory-${version}.pom"
  local code
  if [[ -n "${SPACE_MAVEN_USERNAME:-}" && -n "${SPACE_MAVEN_PASSWORD:-}" ]]; then
    code=$(curl -s -o /dev/null -w '%{http_code}' -u "${SPACE_MAVEN_USERNAME}:${SPACE_MAVEN_PASSWORD}" "$url" 2>/dev/null || echo "000")
  else
    code=$(curl -s -o /dev/null -w '%{http_code}' "$url" 2>/dev/null || echo "000")
  fi
  [[ "$code" == "200" ]]
}

# Build and publish in a single Gradle invocation to avoid stale artifacts
build_and_publish() {
  echo "Building and publishing agent modules..."
  cd "$REPO_ROOT"
  ./gradlew clean :agent:factory:publish --no-configuration-cache || die "Build/publish failed"
  cd - > /dev/null
}

echo "===== Agent SDK Deployment ====="
echo ""

# Invoked by `./version deploy prod`, which owns the version-drift gate (bump-if-changed) before calling this.
check_credentials
version=$(get_version)

# Skip if this version is already published (idempotent deploy).
if already_published "$version"; then
  echo "Version $version is already published — nothing to deploy."
  exit 0
fi

build_and_publish

jar_path="$REPO_ROOT/agent/factory/build/libs/agent-factory-${version}-all.jar"
if [[ -f "$jar_path" ]]; then
  sha256=$(shasum -a 256 "$jar_path" | awk '{print $1}')
else
  sha256="(jar not found at $jar_path)"
fi

echo ""
echo "===== Deployment Successful ====="
echo "Published modules:"
echo "  - agent:factory (and all transitive dependencies)"
echo ""
echo "Repository: https://packages.jetbrains.team/maven/p/ij/intellij-dependencies"
echo "Group ID: org.jetbrains.ifed.*"
echo "Version: $version"
echo "SHA-256: $sha256"
