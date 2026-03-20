#!/bin/sh
set -e

BASE_URL="https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/${IFED_CHANNEL:-stable}"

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

echo "${BLUE}Fetching latest version...${NC}"
LATEST_URL="$BASE_URL/latest.txt"
if command -v curl > /dev/null 2>&1; then
    VERSION=$(curl -fsSL "$LATEST_URL" 2>/dev/null)
elif command -v wget > /dev/null 2>&1; then
    VERSION=$(wget -qO- "$LATEST_URL" 2>/dev/null)
else
    echo "${RED}✗ Neither curl nor wget found${NC}"
    exit 1
fi

if [ -z "$VERSION" ]; then
    echo "${RED}✗ Failed to fetch latest version${NC}"
    echo ""
    echo "Unable to determine the latest version."
    echo "Please check your internet connection or try again later."
    exit 1
fi

echo "${GREEN}✓ Latest version: $VERSION${NC}"

DEFAULT_DOWNLOAD_URL="$BASE_URL/$VERSION/ifed.tar.gz"
DOWNLOAD_URL="${IFED_DOWNLOAD_URL:-$DEFAULT_DOWNLOAD_URL}"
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

TARBALL="/tmp/ifed-$$.tar.gz"
if command -v curl > /dev/null 2>&1; then
    if ! curl -fsSL -o "$TARBALL" "$DOWNLOAD_URL"; then
        echo "${RED}✗ Download failed${NC}"
        echo ""
        echo "Possible reasons:"
        echo "  1. Version $VERSION is not available"
        echo "  2. Server is not accessible"
        echo "  3. Network issues"
        echo ""
        echo "Current URL: $DOWNLOAD_URL"
        echo ""
        echo "To use a specific version or URL:"
        echo "  IFED_DOWNLOAD_URL=http://your-server/ifed.tar.gz curl -fsSL $BASE_URL/install.sh | sh"
        echo ""
        echo "Manual installation:"
        echo "  1. Download ifed.tar.gz from your build machine"
        echo "  2. Run: tar -xzf ifed.tar.gz && ./ifed/ifed"
        exit 1
    fi
elif command -v wget > /dev/null 2>&1; then
    if ! wget -q -O "$TARBALL" "$DOWNLOAD_URL"; then
        echo "${RED}✗ Download failed${NC}"
        exit 1
    fi
else
    echo "${RED}✗ Neither curl nor wget found${NC}"
    exit 1
fi

echo "${GREEN}✓ Downloaded successfully${NC}"

mkdir -p "$INSTALL_DIR"
tar -xzf "$TARBALL" -C "$INSTALL_DIR" --strip-components=1
rm -f "$TARBALL"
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
