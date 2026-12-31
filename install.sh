#!/usr/bin/env bash
# Polar Installer
# Usage: git clone https://github.com/hbsjz-swl/dlc-cli.git && cd dlc-cli && bash install.sh

set -euo pipefail

RELEASE_REPO="hbsjz-swl/dlc-cli"
RELEASE_ASSET_URL="https://github.com/${RELEASE_REPO}/releases/latest/download/dlc.jar"
RAW_BASE_URL="https://raw.githubusercontent.com/${RELEASE_REPO}/main"
GIT_REPO_URL="https://github.com/${RELEASE_REPO}.git"
APP_HOME="${DLC_HOME:-$HOME/.dlc}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TEMP_DIR"' EXIT

echo ""
echo "  Installing Polar - Local AI Coding Agent ..."
echo "  Install dir: $APP_HOME"
echo ""

mkdir -p "$APP_HOME/bin"
JAR_SOURCE=""
if [ -n "${DLC_LOCAL_JAR:-}" ] && [ -f "$DLC_LOCAL_JAR" ]; then
    cp "$DLC_LOCAL_JAR" "$TEMP_DIR/dlc.jar"
    JAR_SOURCE="local build"
elif command -v curl >/dev/null 2>&1 \
    && curl -fLsS --retry 2 --connect-timeout 15 \
        -o "$TEMP_DIR/dlc.jar" "$RELEASE_ASSET_URL"; then
    JAR_SOURCE="GitHub Release"
elif [ -f "$APP_HOME/dlc.jar" ]; then
    echo "  Error: Release download failed. Keeping the installed Polar JAR. Retry later or set DLC_LOCAL_JAR." >&2
    exit 1
elif [ -f "$SCRIPT_DIR/dlc.jar" ]; then
    cp "$SCRIPT_DIR/dlc.jar" "$TEMP_DIR/dlc.jar"
    JAR_SOURCE="legacy repository bootstrap"
elif command -v git >/dev/null 2>&1 \
    && git clone --depth 1 "$GIT_REPO_URL" "$TEMP_DIR/repository" -q \
    && [ -f "$TEMP_DIR/repository/dlc.jar" ]; then
    cp "$TEMP_DIR/repository/dlc.jar" "$TEMP_DIR/dlc.jar"
    JAR_SOURCE="legacy repository bootstrap"
else
    echo "  Error: Could not download the GitHub Release JAR or a bootstrap JAR." >&2
    exit 1
fi

if ! unzip -tq "$TEMP_DIR/dlc.jar" >/dev/null; then
    echo "  Error: The downloaded dlc.jar is invalid." >&2
    exit 1
fi
cp "$TEMP_DIR/dlc.jar" "$APP_HOME/.dlc.jar.new"
mv "$APP_HOME/.dlc.jar.new" "$APP_HOME/dlc.jar"

if [ -f "$SCRIPT_DIR/bin/polar" ]; then
    cp "$SCRIPT_DIR/bin/polar" "$TEMP_DIR/polar"
elif [ -f "$TEMP_DIR/repository/bin/polar" ]; then
    cp "$TEMP_DIR/repository/bin/polar" "$TEMP_DIR/polar"
else
    curl -fLsS --retry 2 -o "$TEMP_DIR/polar" "$RAW_BASE_URL/bin/polar"
fi
if [ -f "$SCRIPT_DIR/bin/dlc" ]; then
    cp "$SCRIPT_DIR/bin/dlc" "$TEMP_DIR/dlc"
elif [ -f "$TEMP_DIR/repository/bin/dlc" ]; then
    cp "$TEMP_DIR/repository/bin/dlc" "$TEMP_DIR/dlc"
else
    curl -fLsS --retry 2 -o "$TEMP_DIR/dlc" "$RAW_BASE_URL/bin/dlc"
fi
if ! bash -n "$TEMP_DIR/polar" || ! bash -n "$TEMP_DIR/dlc"; then
    echo "  Error: Downloaded launcher script is invalid." >&2
    exit 1
fi
install -m 755 "$TEMP_DIR/polar" "$APP_HOME/bin/polar"
install -m 755 "$TEMP_DIR/dlc" "$APP_HOME/bin/dlc"

echo "  jar size: $(du -h "$APP_HOME/dlc.jar" | cut -f1) ($JAR_SOURCE)"
if [ "$JAR_SOURCE" = "legacy repository bootstrap" ]; then
    echo "  Run 'polar upgrade' once more after setup to download the Release asset."
fi

SHELL_NAME="$(basename "${SHELL:-bash}")"
case "$SHELL_NAME" in
    zsh)  PROFILE="$HOME/.zshrc" ;;
    bash) PROFILE="$HOME/.bashrc"
          [ ! -f "$HOME/.bash_profile" ] || PROFILE="$HOME/.bash_profile" ;;
    *)    PROFILE="$HOME/.profile" ;;
esac

PATH_LINE='export PATH="$HOME/.dlc/bin:$PATH"'
if ! grep -qF '.dlc/bin' "$PROFILE" 2>/dev/null; then
    echo "" >> "$PROFILE"
    echo "# DLC - Local AI Coding Agent" >> "$PROFILE"
    echo "$PATH_LINE" >> "$PROFILE"
    echo "  Added PATH to $PROFILE"
fi

echo ""
echo "  Polar installed successfully!"
echo "  Restart your terminal or run: source $PROFILE"
echo ""
