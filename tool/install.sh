#!/bin/sh
set -e

RELEASES_API_URL="${IFED_RELEASES_API_URL:-https://api.github.com/repos/JetBrains-Research/ifed/releases?per_page=100}"
RELEASE_DOWNLOAD_BASE="${IFED_RELEASE_DOWNLOAD_BASE:-https://github.com/JetBrains-Research/ifed/releases/download}"

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m' # No Color

echo "╔════════════════════════════════════════╗"
echo "║   ifed - Federated Compute Tool        ║"
echo "║   Installation Script                  ║"
echo "╚════════════════════════════════════════╝"
echo ""

fetch() {
    if command -v curl > /dev/null 2>&1; then
        curl -fsSL -o "$2" "$1"
    elif command -v wget > /dev/null 2>&1; then
        wget -q -O "$2" "$1"
    else
        echo "${RED}✗ Neither curl nor wget found${NC}" >&2
        return 1
    fi
}

WORK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/ifed-install.XXXXXXXX")
trap 'rm -rf "$WORK_DIR"' EXIT HUP INT TERM

if [ -n "${IFED_VERSION:-}" ]; then
    VERSION="$IFED_VERSION"
else
    echo "${BLUE}Fetching newest published tool release...${NC}"
    if ! fetch "$RELEASES_API_URL" "$WORK_DIR/releases.json"; then
        echo "${RED}✗ Failed to query GitHub Releases${NC}" >&2
        exit 1
    fi
    VERSION=$(awk '{gsub(/"tag_name"/, "\n\"tag_name\""); print}' "$WORK_DIR/releases.json" |
        sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"tool-v\([0-9][0-9]*\.[0-9a-f][0-9a-f]*\)".*/\1/p' |
        grep -E '^[0-9]{6}\.[0-9a-f]{8}$' | head -n 1) || true
fi

if ! printf '%s\n' "$VERSION" | grep -Eq '^[0-9]{6}\.[0-9a-f]{8}$'; then
    echo "${RED}✗ No valid tool-v<version> release found${NC}" >&2
    exit 1
fi
echo "${GREEN}✓ Tool version: $VERSION${NC}"

ARCHIVE_NAME="ifed-$VERSION.tar.gz"
DOWNLOAD_URL="${RELEASE_DOWNLOAD_BASE%/}/tool-v$VERSION/$ARCHIVE_NAME"
INSTALL_DIR="${IFED_INSTALL_DIR:-$HOME/.local/ifed}"

echo "${BLUE}Download URL: $DOWNLOAD_URL${NC}"
echo "${BLUE}Install directory: $INSTALL_DIR${NC}"

if ! command -v java > /dev/null 2>&1; then
    echo "${RED}✗ Java is not installed${NC}"
    echo ""
    echo "Please install Java 17 or later:"
    echo "  • macOS: brew install openjdk@17"
    echo "  • Ubuntu/Debian: sudo apt install openjdk-17-jdk"
    echo "  • Fedora/RHEL: sudo dnf install java-17-openjdk"
    echo ""
    exit 1
fi

JAVA_VERSION=$(java -version 2>&1 | head -n 1 | cut -d'"' -f2 | cut -d'.' -f1)
if [ "$JAVA_VERSION" -lt 17 ] 2>/dev/null; then
    echo "${YELLOW}⚠ Warning: Java version appears old, Java 17+ is recommended${NC}"
else
    echo "${GREEN}✓ Java found:${NC} $(java -version 2>&1 | head -n 1)"
fi

TARBALL="$WORK_DIR/$ARCHIVE_NAME"
if ! fetch "$DOWNLOAD_URL" "$TARBALL" || ! fetch "$DOWNLOAD_URL.sha256" "$WORK_DIR/$ARCHIVE_NAME.sha256"; then
    echo "${RED}✗ Download failed: $DOWNLOAD_URL${NC}" >&2
    exit 1
fi

CHECKSUM_LINE=$(cat "$WORK_DIR/$ARCHIVE_NAME.sha256")
CHECKSUM_HASH=${CHECKSUM_LINE%% *}
if ! printf '%s\n' "$CHECKSUM_HASH" | grep -Eq '^[0-9a-f]{64}$' || [ "$CHECKSUM_LINE" != "$CHECKSUM_HASH  $ARCHIVE_NAME" ]; then
    echo "${RED}✗ Invalid checksum file or archive name${NC}" >&2
    exit 1
fi
if command -v sha256sum > /dev/null 2>&1; then
    ACTUAL_HASH=$(sha256sum "$TARBALL" | cut -d ' ' -f 1)
elif command -v shasum > /dev/null 2>&1; then
    ACTUAL_HASH=$(shasum -a 256 "$TARBALL" | cut -d ' ' -f 1)
else
    echo "${RED}✗ sha256sum or shasum is required${NC}" >&2
    exit 1
fi
if [ "$ACTUAL_HASH" != "$CHECKSUM_HASH" ]; then
    echo "${RED}✗ SHA-256 mismatch for $ARCHIVE_NAME${NC}" >&2
    exit 1
fi
echo "${GREEN}✓ SHA-256 verified${NC}"

mkdir -p "$INSTALL_DIR"
tar -xzf "$TARBALL" -C "$INSTALL_DIR" --strip-components=1
chmod +x "$INSTALL_DIR/ifed"


echo "$VERSION" > "$INSTALL_DIR/version.txt"

echo "${GREEN}✓ Installation complete!${NC}"

SHELL_RC=""
SHELL_NAME=""
USER_SHELL=$(basename "$SHELL")
case "$USER_SHELL" in
    zsh)
        SHELL_RC="$HOME/.zshrc"
        SHELL_NAME="zsh"
        ;;
    bash)
        # Try .bash_profile first (macOS), then .bashrc (Linux)
        if [ -f "$HOME/.bash_profile" ]; then
            SHELL_RC="$HOME/.bash_profile"
        else
            SHELL_RC="$HOME/.bashrc"
        fi
        SHELL_NAME="bash"
        ;;
    fish)
        SHELL_RC="$HOME/.config/fish/config.fish"
        SHELL_NAME="fish"
        ;;
    ksh|ksh93)
        SHELL_RC="$HOME/.kshrc"
        SHELL_NAME="ksh"
        ;;
    tcsh)
        SHELL_RC="$HOME/.tcshrc"
        SHELL_NAME="tcsh"
        ;;
    *)
        # Try to detect from existing files
        if [ -f "$HOME/.zshrc" ]; then
            SHELL_RC="$HOME/.zshrc"
            SHELL_NAME="zsh"
        elif [ -f "$HOME/.bashrc" ]; then
            SHELL_RC="$HOME/.bashrc"
            SHELL_NAME="bash"
        elif [ -f "$HOME/.bash_profile" ]; then
            SHELL_RC="$HOME/.bash_profile"
            SHELL_NAME="bash"
        elif [ -f "$HOME/.profile" ]; then
            SHELL_RC="$HOME/.profile"
            SHELL_NAME="sh"
        fi
        ;;
esac

if [ -f "$INSTALL_DIR/ifed" ] && [ -x "$INSTALL_DIR/ifed" ]; then
    echo "${GREEN}✓ Installation verified!${NC}"
else
    echo "${RED}✗ Installation verification failed${NC}"
    exit 1
fi

if ! echo "$PATH" | grep -q "$INSTALL_DIR"; then
    if [ -n "$SHELL_RC" ]; then
        if ! grep -q "ifed" "$SHELL_RC" 2>/dev/null; then
            mkdir -p "$(dirname "$SHELL_RC")"
            echo "" >> "$SHELL_RC"
            echo "# ifed - Federated Compute Tool (added by install script)" >> "$SHELL_RC"
            case "$SHELL_NAME" in
                fish)
                    echo "set -gx PATH \$PATH $INSTALL_DIR" >> "$SHELL_RC"
                    ;;
                tcsh)
                    echo "setenv PATH \${PATH}:$INSTALL_DIR" >> "$SHELL_RC"
                    ;;
                *)
                    echo "export PATH=\"\$PATH:$INSTALL_DIR\"" >> "$SHELL_RC"
                    ;;
            esac

            echo "${GREEN}✓ Added to $SHELL_RC${NC}"
            echo ""
            echo "To activate ifed immediately, run:"
            echo "  source $SHELL_RC"
        fi
    else
        echo "${YELLOW}⚠ Could not detect shell RC file${NC}"
        echo "Add to your shell config manually:"
        echo "  For bash/zsh/ksh: export PATH=\"\$PATH:$INSTALL_DIR\""
        echo "  For fish:         set -gx PATH \$PATH $INSTALL_DIR"
        echo "  For tcsh:         setenv PATH \${PATH}:$INSTALL_DIR"
    fi
fi

# Install shell completions
"$INSTALL_DIR/ifed" completions 2>/dev/null && echo "${GREEN}✓ Shell completions installed${NC}" || true
