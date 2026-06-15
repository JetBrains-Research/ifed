#!/bin/bash
if (set -o | grep -q pipefail); then
  set -o pipefail
fi

# set -x
set -euo pipefail

cry() { echo "$0: $*" >&2; }
die() { cry "$*"; exit 24; }

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(realpath "$SCRIPT_DIR/..")
DIST_DIR="tool/build/dist"

ensure_gradle_wrapper() {
  local wrapper_jar="$REPO_ROOT/gradle/wrapper/gradle-wrapper.jar"
  if [ -f "$wrapper_jar" ]; then
    return
  fi
  echo "Downloading Gradle wrapper jar..."
  local props="$REPO_ROOT/gradle/wrapper/gradle-wrapper.properties"
  local dist_url
  dist_url=$(grep distributionUrl "$props" | cut -d'=' -f2 | sed 's/\\//g')
  local gradle_version
  gradle_version=$(echo "$dist_url" | grep -oE '[0-9]+\.[0-9]+(\.[0-9]+)?')
  local jar_url="https://raw.githubusercontent.com/gradle/gradle/v${gradle_version}/gradle/wrapper/gradle-wrapper.jar"
  curl -fsSL -o "$wrapper_jar" "$jar_url" || die "Failed to download Gradle wrapper jar"
  echo "Gradle wrapper jar downloaded."
}

publish_artifact() {
  local remote_url=$1
  local artifact_path=$2
  if [[ -z "${FEDOR_PUBLISH_TOKEN}" ]]; then
    die "FEDOR_PUBLISH_TOKEN is not set"
  fi

  local attempt
  for attempt in 1 2 3; do
    if curl -Ssif -H "Authorization: Bearer $FEDOR_PUBLISH_TOKEN" "$remote_url" -T "$artifact_path" > /dev/null 2>&1; then
      return
    fi
    if [[ $attempt -lt 3 ]]; then
      sleep "$((attempt * 2))"
    fi
  done
  die "cannot $*"
}

publish_package() {
  echo "Publishing..."
  local remote_url=$1
  local version=$2
  local channel_url=$3
  local install_script="$DIST_DIR/install.sh"

  cp "$REPO_ROOT/tool/install.sh" "$install_script"

  echo "$version" > "$DIST_DIR/version.txt"
  publish_artifact "$remote_url/" "$DIST_DIR/ifed.tar.gz"
  publish_artifact "$remote_url/" "$DIST_DIR/version.txt"

  echo "$version" > "$DIST_DIR/latest.txt"
  publish_artifact "$channel_url/" "$DIST_DIR/latest.txt"
  publish_artifact "$channel_url/" "$install_script"
}

find_shadow_jar() {
  local pattern="$REPO_ROOT/tool/build/libs/tool-*-all.jar"
  local jar_file
  jar_file=$(ls -t $pattern 2>/dev/null | head -1)
  if [ -z "$jar_file" ]; then
    die "Shadow JAR not found matching $pattern"
  fi
  echo "$jar_file"
}

compute_jar_version() {
  local jar_file=$1
  local hash
  hash=$(shasum -a 256 "$jar_file" | cut -c1-8)
  if [ -z "$hash" ]; then
    die "Failed to compute hash of JAR file"
  fi
  local date_part
  date_part=$(date +%y%m%d)
  echo "${date_part}.${hash}"
}

build_package() {
  if [[ "$channel" == "stable" ]]; then
    echo "Promoting..."
  else
    echo "Building..."
  fi
  cd "$REPO_ROOT"
  ensure_gradle_wrapper
  ./gradlew :tool:shadowJar --no-configuration-cache > /dev/null
  cd - > /dev/null

  rm -rf "$DIST_DIR"
  mkdir -p "$DIST_DIR/ifed"
  cp "$(find_shadow_jar)" "$DIST_DIR/ifed/ifed.jar"

  cat > "$DIST_DIR/ifed/ifed" << 'EOF'
#!/bin/bash
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$SCRIPT_DIR/ifed.jar"
if ! command -v java &> /dev/null; then
    echo "Error: Java is not installed or not in PATH"
    echo "Please install Java 17 or later"
    exit 1
fi
exec java -Djava.awt.headless=true -jar "$JAR" "$@"
EOF

  chmod +x "$DIST_DIR/ifed/ifed"
  echo "Packing..."
  cd "$DIST_DIR"; tar -czf ifed.tar.gz ifed/; cd - > /dev/null
}

# ifed upgrade uses 'stable' channel by default
channel="${1:-stgn}"
if [[ "$channel" == -* ]]; then
  die "unknown argument: $channel (usage: $0 [channel])"
fi
if [[ $# -gt 1 ]]; then
  die "too many arguments (usage: $0 [channel])"
fi
base_url="https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool"
channel_url="$base_url/$channel"

# Deps get mirrored to the GCS bucket tied to this channel's env.
# Caller can override via IFED_DEPS_GCS_BUCKET.
if [[ -z "${IFED_DEPS_GCS_BUCKET:-}" ]]; then
  case "$channel" in
    stable) export IFED_DEPS_GCS_BUCKET=ifed-prod-deps ;;
    *)      export IFED_DEPS_GCS_BUCKET=ifed-stgn-deps ;;
  esac
fi

# Deploy native dependencies first (before building the tool, so bridge-version.txt is up to date)
deploy_deps() {
  local target=$1
  local output
  local status
  printf "  %-14s" "$target:"
  if output=$("$REPO_ROOT/engine/pytorch/agent/deploy.sh" "$target" 2>&1); then
    if echo "$output" | grep -q "^Already deployed:"; then
      local ver
      ver=$(echo "$output" | grep "^Version:" | awk '{print $2}')
      echo "already deployed ($ver)"
    else
      local ver size
      ver=$(echo "$output" | grep "^Version:" | awk '{print $2}')
      size=$(echo "$output" | grep "^Tarball:" | awk '{print $2, $3}')
      echo "deployed ($ver, ${size:-?})"
    fi
  else
    status=$?
    echo "FAILED (exit $status)"
    echo "$output" | tail -5 >&2
    exit $status
  fi
}

# stable = promote deps validated on stgn (stgn -> prod) before deploying.
if [[ "$channel" == "stable" ]]; then
  "$REPO_ROOT/script/common/promote-deps.sh"
fi

echo "Deploying deps..."
deploy_deps macos
deploy_deps linux-x86_64

build_package
jar_file=$(find_shadow_jar)
jar_version=$(compute_jar_version "$jar_file")
remote_url="$channel_url/$jar_version"
publish_package "$remote_url" "$jar_version" "$channel_url"

echo ""
echo "Channel: $channel"
echo "Version: $jar_version"
echo "Install: curl -fsSL $channel_url/install.sh | sh"
