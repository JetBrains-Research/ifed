#!/bin/sh
# Install script for ifed tool
# Usage: curl -fsSL https://your-url/install.sh | sh
#    or: wget -qO- https://your-url/install.sh | sh

set -e

# ============================================================================
# CONFIGURATION - Update this URL to where you host ifed.tar.gz
# ============================================================================
DEFAULT_DOWNLOAD_URL="https://jetbrains.team/p/fed/repositories/ifed/files/yuraaka/agent-rest/tool/install.sh"
# Or use a direct URL like:
# DEFAULT_DOWNLOAD_URL="http://192.168.1.100:8080/ifed.tar.gz"
# DEFAULT_DOWNLOAD_URL="https://artifacts.company.com/ifed/ifed.tar.gz"
# ============================================================================

# Colors for output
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

# Use environment variable if set, otherwise use default
DOWNLOAD_URL="${IFED_DOWNLOAD_URL:-$DEFAULT_DOWNLOAD_URL}"
INSTALL_DIR="${IFED_INSTALL_DIR:-$HOME/.local/ifed}"

echo -e "${BLUE}Download URL: $DOWNLOAD_URL${NC}"
echo -e "${BLUE}Install directory: $INSTALL_DIR${NC}"
echo ""

# Check if Java is installed
if ! command -v java > /dev/null 2>&1; then
    echo -e "${RED}✗ Java is not installed${NC}"
    echo ""
    echo "Please install Java 17 or later:"
    echo "  • macOS: brew install openjdk@17"
    echo "  • Ubuntu/Debian: sudo apt install openjdk-17-jdk"
    echo "  • Fedora/RHEL: sudo dnf install java-17-openjdk"
    echo ""
    exit 1
fi

# Check Java version
JAVA_VERSION=$(java -version 2>&1 | head -n 1 | cut -d'"' -f2 | cut -d'.' -f1)
if [ "$JAVA_VERSION" -lt 17 ] 2>/dev/null; then
    echo -e "${YELLOW}⚠ Warning: Java version appears old, Java 17+ is recommended${NC}"
else
    echo -e "${GREEN}✓ Java found:${NC} $(java -version 2>&1 | head -n 1)"
fi
echo ""

# Download tarball
TARBALL="/tmp/ifed-$$.tar.gz"
echo "Downloading ifed from: $DOWNLOAD_URL"

if command -v curl > /dev/null 2>&1; then
    if ! curl -fsSL -o "$TARBALL" "$DOWNLOAD_URL"; then
        echo -e "${RED}✗ Download failed${NC}"
        echo ""
        echo "Possible reasons:"
        echo "  1. URL is incorrect - check DEFAULT_DOWNLOAD_URL in install.sh"
        echo "  2. Server is not accessible"
        echo "  3. Network issues"
        echo ""
        echo "Current URL: $DOWNLOAD_URL"
        echo ""
        echo "To use a different URL:"
        echo "  IFED_DOWNLOAD_URL=http://your-server/ifed.tar.gz curl ... | sh"
        echo ""
        echo "Manual installation:"
        echo "  1. Download ifed.tar.gz from your build machine"
        echo "  2. Run: tar -xzf ifed.tar.gz && ./ifed/ifed"
        exit 1
    fi
elif command -v wget > /dev/null 2>&1; then
    if ! wget -q -O "$TARBALL" "$DOWNLOAD_URL"; then
        echo -e "${RED}✗ Download failed${NC}"
        exit 1
    fi
else
    echo -e "${RED}✗ Neither curl nor wget found${NC}"
    exit 1
fi

echo -e "${GREEN}✓ Downloaded successfully${NC}"
echo ""

# Create installation directory
echo "Installing to: $INSTALL_DIR"
mkdir -p "$INSTALL_DIR"

# Extract
echo "Extracting..."
tar -xzf "$TARBALL" -C "$INSTALL_DIR" --strip-components=1
rm -f "$TARBALL"

# Make executable
chmod +x "$INSTALL_DIR/ifed"

echo ""
echo -e "${GREEN}✅ Installation complete!${NC}"
echo ""
echo "Installed location: $INSTALL_DIR"
echo ""

# Detect shell and config file
SHELL_RC=""
SHELL_NAME=""

# Get the user's actual shell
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

# Check if already in PATH
if echo "$PATH" | grep -q "$INSTALL_DIR"; then
    echo -e "${GREEN}✓ Already in PATH${NC}"
    echo ""
    echo "You can now run:"
    echo "  ifed new mytask"
else
    echo "To use ifed, add it to your PATH:"
    echo ""
    echo "  export PATH=\"\$PATH:$INSTALL_DIR\""
    echo ""

    # Auto add to PATH (non-interactive when piped)
    if [ -t 0 ]; then
        # Interactive mode
        printf "Add to PATH now? (Y/n) "
        read -r REPLY
        REPLY=${REPLY:-Y}
    else
        # Non-interactive (piped from curl)
        echo "Running in non-interactive mode, adding to PATH automatically..."
        REPLY="Y"
    fi

    case "$REPLY" in
        [Yy]*)
            if [ -n "$SHELL_RC" ]; then
                # Check if already added
                if grep -q "ifed" "$SHELL_RC" 2>/dev/null; then
                    echo -e "${YELLOW}⚠ ifed entry already exists in $SHELL_RC${NC}"
                else
                    # Create config directory if needed (for fish)
                    mkdir -p "$(dirname "$SHELL_RC")"

                    echo "" >> "$SHELL_RC"
                    echo "# ifed - Federated Compute Tool (added by install script)" >> "$SHELL_RC"

                    # Use appropriate syntax for each shell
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

                    echo -e "${GREEN}✓ Added to $SHELL_RC${NC}"
                fi
                echo ""
                echo "To activate now, run:"
                echo "  source $SHELL_RC"
                echo ""
                echo "Or open a new terminal"
            else
                echo -e "${YELLOW}⚠ Could not detect shell RC file${NC}"
                echo ""
                echo "Add to your shell config manually:"
                echo "  For bash/zsh/ksh: export PATH=\"\$PATH:$INSTALL_DIR\""
                echo "  For fish:         set -gx PATH \$PATH $INSTALL_DIR"
                echo "  For tcsh:         setenv PATH \${PATH}:$INSTALL_DIR"
            fi
            ;;
    esac
fi

echo ""
echo "Quick test:"
echo "  $INSTALL_DIR/ifed new test-task"
echo ""
echo "Or if added to PATH:"
echo "  ifed new test-task"
echo ""

# Test installation
if [ -f "$INSTALL_DIR/ifed" ] && [ -x "$INSTALL_DIR/ifed" ]; then
    echo -e "${GREEN}✅ Installation verified!${NC}"
else
    echo -e "${RED}✗ Installation verification failed${NC}"
    exit 1
fi
