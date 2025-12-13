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

parse_version() {
  local version_file="$REPO_ROOT/VERSION"
  if [[ ! -f "$version_file" ]]; then
    die "VERSION file not found"
  fi

  VERSION=$(cat "$version_file")
  if [ -z "$VERSION" ]; then
    die "VERSION file is empty"
  fi

  echo "$VERSION"
}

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

  # Generate install.sh with the correct version
  local install_script="$DIST_DIR/install.sh"
  sed "s|DEFAULT_DOWNLOAD_URL=\".*\"|DEFAULT_DOWNLOAD_URL=\"$remote_url/ifed.tar.gz\"|" \
    "$REPO_ROOT/tool/install.sh" > "$install_script"

  publish_artifact "$remote_url/" "$DIST_DIR/ifed.tar.gz"
  publish_artifact "$remote_url/" "$install_script"
}

build_package() {
  echo "Building..."
  cd "$REPO_ROOT"; ./gradlew :tool:shadowJar --no-configuration-cache > /dev/null; cd - > /dev/null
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

version=$(parse_version)
remote_url="https://packages.jetbrains.team/files/p/fed/fedor/ifed/$version"
build_package
publish_package "$remote_url" "$version"

echo ""
echo "Installation:"
echo "  curl -fsSL $remote_url/install.sh | sh"
