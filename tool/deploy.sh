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

get_git_sha() {
  cd "$REPO_ROOT"

  # Check for uncommitted changes
  if ! git diff --quiet || ! git diff --staged --quiet; then
    die "Repository has uncommitted changes. Please commit or stash them first."
  fi

  # Check for untracked files
  if [[ -n $(git ls-files --others --exclude-standard) ]]; then
    echo "Warning: Repository has untracked files" >&2
  fi

  local sha=$(git rev-parse --short=8 HEAD)
  if [ -z "$sha" ]; then
    die "Failed to get git SHA"
  fi
  echo "$sha"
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
  local git_sha=$2
  local base_url=$3

  # Generate install.sh with the correct version
  local install_script="$DIST_DIR/install.sh"
  sed "s|DEFAULT_DOWNLOAD_URL=\".*\"|DEFAULT_DOWNLOAD_URL=\"$remote_url/ifed.tar.gz\"|" \
    "$REPO_ROOT/tool/install.sh" > "$install_script"

  # Upload package and install script to versioned directory
  publish_artifact "$remote_url/" "$DIST_DIR/ifed.tar.gz"
  publish_artifact "$remote_url/" "$install_script"

  # Create and upload latest.txt with git SHA
  echo "$git_sha" > "$DIST_DIR/latest.txt"
  publish_artifact "$base_url/" "$DIST_DIR/latest.txt"
}

build_package() {
  echo "Building..."
  cd "$REPO_ROOT"
  # Clean build to ensure fresh version.txt generation
  ./gradlew :tool:clean :tool:shadowJar --no-configuration-cache --no-build-cache > /dev/null
  cd - > /dev/null

  # Read version from generated file
  local version_file="$REPO_ROOT/tool/build/generated/buildInfo/version.txt"
  if [ ! -f "$version_file" ]; then
    die "Version file not found at $version_file"
  fi

  local jar_version=$(cat "$version_file" | tr -d '[:space:]')
  if [ -z "$jar_version" ] || [ "$jar_version" = "unknown" ]; then
    die "Failed to extract valid version from build"
  fi

  rm -rf "$DIST_DIR"
  mkdir -p "$DIST_DIR/ifed"
  cp tool/build/libs/tool-shadowJar-1.0.0-all.jar "$DIST_DIR/ifed/ifed.jar"

  echo "$jar_version"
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

# Verify repository state before building
get_git_sha  # This will check for uncommitted changes

base_url="https://packages.jetbrains.team/files/p/fed/fedor/ifed"

# Build package and extract version from JAR
jar_version=$(build_package)
remote_url="$base_url/$jar_version"

# Use JAR's version for upload
publish_package "$remote_url" "$jar_version" "$base_url"

echo ""
echo "Version: $jar_version"
echo "Installation:"
echo "  curl -fsSL $remote_url/install.sh | sh"
