#!/bin/bash
# Build distribution package for ifed tool

set -e

echo "Building ifed distribution..."

# Get to project root
cd "$(dirname "$0")/.."

# Build the fat jar
./gradlew :tool:shadowJar --no-configuration-cache

# Create distribution directory
DIST_DIR="tool/build/dist/ifed"
rm -rf tool/build/dist
mkdir -p "$DIST_DIR"

# Copy the jar
cp tool/build/libs/tool-shadowJar-1.0.0-all.jar "$DIST_DIR/ifed.jar"

# Create executable launcher script
cat > "$DIST_DIR/ifed" << 'EOF'
#!/bin/bash
# ifed - Federated Compute Tool

# Find the directory where this script is located
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$SCRIPT_DIR/ifed.jar"

# Check if Java is available
if ! command -v java &> /dev/null; then
    echo "Error: Java is not installed or not in PATH"
    echo "Please install Java 17 or later"
    exit 1
fi

# Run the tool
exec java -jar "$JAR" "$@"
EOF

chmod +x "$DIST_DIR/ifed"

# Create README
cat > "$DIST_DIR/README.md" << 'EOF'
# ifed - Federated Compute Tool

## Requirements
- Java 17 or later

## Installation

1. Extract this directory anywhere on your system
2. Run: `./ifed <command>`

Or add to PATH:
```bash
# Add to ~/.bashrc or ~/.zshrc
export PATH="$PATH:/path/to/ifed"
```

## Usage

```bash
# Create new federated task
./ifed new mytask

# Start federated task
./ifed start mytask --driver localhost:8080

# Check status
./ifed status <task-id> --driver localhost:8080
```

## Quick Start

```bash
# Create a new task
./ifed new hello-world

# Edit hello-world/task.yaml and hello-world/Task.kt

# Run locally for testing
cd hello-world
kotlin Task.kt
```
EOF

# Create tarball
cd tool/build/dist
tar -czf ifed.tar.gz ifed/
cd ../../..

echo ""
echo "✅ Distribution built successfully!"
echo ""
echo "📦 Package: tool/build/dist/ifed.tar.gz"
echo "📝 Size: $(du -h tool/build/dist/ifed.tar.gz | cut -f1)"
echo ""
echo "To install on another machine:"
echo "  curl -fsSL https://jetbrains.team/p/fed/repositories/ifed/files/yuraaka/agent-rest/tool/install.sh | sh"
echo ""
echo "Or manually:"
echo "  1. Copy tool/build/dist/ifed.tar.gz to target machine"
echo "  2. Extract: tar -xzf ifed.tar.gz"
echo "  3. Run: ./ifed/ifed new mytask"
