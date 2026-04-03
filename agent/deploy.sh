#!/bin/bash
if (set -o | grep -q pipefail); then
  set -o pipefail
fi

set -euo pipefail

cry() { echo "$0: $*" >&2; }
die() { cry "$*"; exit 24; }

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(realpath "$SCRIPT_DIR/..")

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

# Build and test
build_modules() {
  echo "Building agent modules..."
  cd "$REPO_ROOT"
  ./gradlew clean :agent:factory:shadowJar --no-configuration-cache || die "Build failed"
  cd - > /dev/null
}

# Get version from agent:factory module
get_version() {
  cd "$REPO_ROOT"
  local version
  version=$(./gradlew :agent:factory:properties -q | grep "^version:" | awk '{print $2}')
  if [[ -z "$version" ]]; then
    die "Failed to determine version"
  fi
  echo "$version"
  cd - > /dev/null
}

# Publish to Maven repository
publish_modules() {
  echo "Publishing agent modules to Maven repository..."
  cd "$REPO_ROOT"
  ./gradlew :agent:factory:publish --no-configuration-cache || die "Publish failed"
  cd - > /dev/null
}

echo "===== Agent SDK Deployment ====="
echo ""

check_credentials
version=$(get_version)
build_modules
publish_modules

jar_path="$REPO_ROOT/agent/factory/build/libs/agent-factory-${version}.jar"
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
