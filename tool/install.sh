#!/bin/sh
set -e

RELEASE_REPOSITORY="${IFED_RELEASE_REPOSITORY:-JetBrains-Research/ifed}"
RELEASES_API_URL="${IFED_RELEASES_API_URL:-https://api.github.com/repos/$RELEASE_REPOSITORY/releases?per_page=100}"
RELEASE_DOWNLOAD_BASE="${IFED_RELEASE_DOWNLOAD_BASE:-https://github.com/$RELEASE_REPOSITORY/releases/download}"
CHANNEL="${IFED_CHANNEL:-stable}"
case "$CHANNEL" in
    stable|stgn) ;;
    *) echo "Unsupported CLI channel: $CHANNEL (expected stable or stgn)" >&2; exit 1 ;;
esac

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

fetch_http() {
    if command -v curl > /dev/null 2>&1; then
        curl -fsSL -o "$2" "$1" 2>/dev/null
    elif command -v wget > /dev/null 2>&1; then
        wget -q -O "$2" "$1" 2>/dev/null
    else
        return 1
    fi
}

fetch_api() {
    if fetch_http "$1" "$3"; then return 0; fi
    rm -f "$3"
    if command -v gh > /dev/null 2>&1 && gh api "$2" > "$3"; then return 0; fi
    echo "GitHub release access failed. Run gh auth login with an account that can read $RELEASE_REPOSITORY." >&2
    return 1
}

fetch_asset() {
    asset=$1
    destination="$WORK_DIR/$asset"
    url="${RELEASE_DOWNLOAD_BASE%/}/tool-v$VERSION/$asset"
    if fetch_http "$url" "$destination"; then return 0; fi
    rm -f "$destination"
    if command -v gh > /dev/null 2>&1 && gh release download "tool-v$VERSION" --repo "$RELEASE_REPOSITORY" --pattern "$asset" --dir "$WORK_DIR"; then
        test -s "$destination" && return 0
    fi
    echo "GitHub release asset access failed. Run gh auth login with an account that can read $RELEASE_REPOSITORY." >&2
    return 1
}

WORK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/ifed-install.XXXXXXXX")
trap 'rm -rf "$WORK_DIR"' EXIT HUP INT TERM

if ! command -v python3 > /dev/null 2>&1; then
    echo "Python 3 is required to read GitHub release metadata." >&2
    exit 1
fi

VERSION="${IFED_VERSION:-}"
if [ -n "$VERSION" ]; then
    if ! printf '%s\n' "$VERSION" | grep -Eq '^[0-9]{6}\.[0-9a-f]{8}$'; then
        echo "Invalid CLI version: $VERSION" >&2
        exit 1
    fi
    fetch_api "https://api.github.com/repos/$RELEASE_REPOSITORY/releases/tags/tool-v$VERSION" \
        "repos/$RELEASE_REPOSITORY/releases/tags/tool-v$VERSION" "$WORK_DIR/release.json" || exit 1
    if ! python3 - "$WORK_DIR/release.json" "$CHANNEL" "$VERSION" <<'PY'
import json, sys
release = json.load(open(sys.argv[1]))
version = sys.argv[3]
allowed = release.get("tag_name") == "tool-v" + version and not release.get("draft", False)
allowed = allowed and (sys.argv[2] == "stgn" or not release.get("prerelease", False))
if not allowed:
    sys.exit("tool-v" + version + " is not available on channel " + sys.argv[2])
PY
    then exit 1; fi
else
    echo "${BLUE}Fetching newest $CHANNEL tool release...${NC}"
    page=1
    while [ "$page" -le 20 ]; do
        case "$RELEASES_API_URL" in *\?*) separator='&' ;; *) separator='?' ;; esac
        fetch_api "$RELEASES_API_URL${separator}page=$page" \
            "repos/$RELEASE_REPOSITORY/releases?per_page=100&page=$page" "$WORK_DIR/releases.json" || exit 1
        VERSION=$(python3 - "$WORK_DIR/releases.json" "$CHANNEL" <<'PY'
import json, re, sys
releases = json.load(open(sys.argv[1]))
if not isinstance(releases, list):
    sys.exit("GitHub Releases returned invalid metadata")
for release in releases:
    tag = release.get("tag_name", "")
    if release.get("draft", False) or (sys.argv[2] == "stable" and release.get("prerelease", False)):
        continue
    if re.fullmatch(r"tool-v\d{6}\.[0-9a-f]{8}", tag):
        print(tag[6:])
        break
else:
    if not releases:
        print("__END__")
PY
        )
        if [ "$VERSION" = '__END__' ]; then VERSION=''; break; fi
        if [ -n "$VERSION" ]; then break; fi
        page=$((page + 1))
    done
fi

if ! printf '%s\n' "$VERSION" | grep -Eq '^[0-9]{6}\.[0-9a-f]{8}$'; then
    echo "${RED}✗ No valid tool-v<version> release found${NC}" >&2
    exit 1
fi
echo "${GREEN}✓ Tool version: $VERSION (channel: $CHANNEL)${NC}"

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
if ! fetch_asset "$ARCHIVE_NAME" || ! fetch_asset "$ARCHIVE_NAME.sha256"; then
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
if [ "${IFED_SKIP_CHANNEL_SAVE:-0}" != 1 ]; then
    mkdir -p "$HOME/.ifed"
    if [ "$CHANNEL" = stable ]; then rm -f "$HOME/.ifed/channel"; else printf '%s\n' "$CHANNEL" > "$HOME/.ifed/channel"; fi
fi

echo "${GREEN}✓ Installation complete!${NC}"

if [ "${IFED_SKIP_SHELL_SETUP:-0}" = 1 ]; then exit 0; fi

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
