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



publish_artifact() {
  local remote_url=$1
  local artifact_path=$2
  if [[ -z "${FEDOR_PUBLISH_TOKEN}" ]]; then
    die "FEDOR_PUBLISH_TOKEN is not set"
  fi

  curl -Ssif -H "Authorization: Bearer $FEDOR_PUBLISH_TOKEN" "$remote_url" -T "$artifact_path" > /dev/null || die "cannot $*"
}

publish_package() {
  echo "Uploading..."
  local remote_url=$1
  local version=$2
  local base_url=$3
  local install_script="$DIST_DIR/install.sh"
  sed "s|DEFAULT_DOWNLOAD_URL=\".*\"|DEFAULT_DOWNLOAD_URL=\"$remote_url/ifed.tar.gz\"|" \
    "$REPO_ROOT/tool/install.sh" > "$install_script"

  echo "$version" > "$DIST_DIR/version.txt"
  publish_artifact "$remote_url/" "$DIST_DIR/ifed.tar.gz"
  publish_artifact "$remote_url/" "$install_script"
  publish_artifact "$remote_url/" "$DIST_DIR/version.txt"
  echo "$version" > "$DIST_DIR/latest.txt"
  publish_artifact "$base_url/" "$DIST_DIR/latest.txt"
}

compute_jar_version() {
  local jar_file="$REPO_ROOT/tool/build/libs/tool-shadowJar-1.0.0-all.jar"
  if [ ! -f "$jar_file" ]; then
    die "JAR file not found at $jar_file"
  fi

  local version
  version=$(shasum -a 256 "$jar_file" | cut -c1-8)
  if [ -z "$version" ]; then
    die "Failed to compute hash of JAR file"
  fi
  echo "$version"
}

build_package() {
  echo "Building..."
  cd "$REPO_ROOT"
  ./gradlew :tool:shadowJar --no-configuration-cache > /dev/null
  cd - > /dev/null

  rm -rf "$DIST_DIR"
  mkdir -p "$DIST_DIR/ifed"
  cp tool/build/libs/tool-shadowJar-1.0.0-all.jar "$DIST_DIR/ifed/ifed.jar"

  cat > "$DIST_DIR/ifed/ifed" << 'EOF'
#!/bin/bash
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$SCRIPT_DIR/ifed.jar"
if ! command -v java &> /dev/null; then
    echo "Error: Java is not installed or not in PATH"
    echo "Please install Java 17 or later"
    exit 1
fi
exec java -jar "$JAR" "$@"
EOF

  chmod +x "$DIST_DIR/ifed/ifed"
  echo "Packing..."
  cd "$DIST_DIR"; tar -czf ifed.tar.gz ifed/; cd - > /dev/null
}

base_url="https://packages.jetbrains.team/files/p/fed/fedor/ifed"
build_package
jar_version=$(compute_jar_version)
remote_url="$base_url/$jar_version"
publish_package "$remote_url" "$jar_version" "$base_url"

echo ""
echo "Version: $jar_version"
echo "Installation:"
echo "  curl -fsSL $remote_url/install.sh | sh"
