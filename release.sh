#!/usr/bin/env bash
# Build a Polar JAR and publish it as a GitHub Release asset.
# GitHub's git repository file limit is 100 MB. Release assets support larger files.

set -euo pipefail
umask 077

RELEASE_REPO="hbsjz-swl/dlc-cli"
RELEASE_GIT_URL="https://github.com/${RELEASE_REPO}.git"
API_URL="https://api.github.com/repos/${RELEASE_REPO}/releases"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DRY_RUN="${1:-}"

echo ""
echo "  [1/3] Building jar..."
cd "$SCRIPT_DIR"
mvn package -DskipTests -q
JAR_PATH="$(find target -maxdepth 1 -type f -name 'dlc-*-SNAPSHOT.jar' -print -quit)"
if [ -z "$JAR_PATH" ] || [ ! -f "$JAR_PATH" ]; then
    echo "  Error: Maven did not produce the Polar JAR." >&2
    exit 1
fi
if ! unzip -tq "$JAR_PATH" >/dev/null; then
    echo "  Error: The built JAR is not a valid ZIP/JAR archive." >&2
    exit 1
fi
echo "  Done. $(du -h "$JAR_PATH" | awk '{print $1}') $(basename "$JAR_PATH")"

if [ "$DRY_RUN" = "--dry-run" ]; then
    echo "  Dry run complete. No release, Git commit, or push was created."
    exit 0
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
SOURCE_COMMIT="$(git -C "$SCRIPT_DIR" rev-parse --short HEAD)"
TAG="polar-$(date -u '+%Y%m%d-%H%M%S')-${SOURCE_COMMIT}-$$"

echo ""
echo "  [2/3] Updating the small launcher files in ${RELEASE_REPO}..."
git clone --depth 1 "$RELEASE_GIT_URL" "$WORK_DIR/release-repo" -q
RELEASE_DIR="$WORK_DIR/release-repo"
cp "$SCRIPT_DIR/install.sh" "$RELEASE_DIR/install.sh"
cp "$SCRIPT_DIR/install.bat" "$RELEASE_DIR/install.bat"
mkdir -p "$RELEASE_DIR/bin"
cp "$SCRIPT_DIR/bin/polar" "$RELEASE_DIR/bin/polar"
cp "$SCRIPT_DIR/bin/polar.cmd" "$RELEASE_DIR/bin/polar.cmd"
cp "$SCRIPT_DIR/bin/dlc" "$RELEASE_DIR/bin/dlc"
cp "$SCRIPT_DIR/bin/dlc.cmd" "$RELEASE_DIR/bin/dlc.cmd"
cp "$SCRIPT_DIR/README.md" "$RELEASE_DIR/README.md"

# Keep the existing small JAR in the repository temporarily. Older installed
# updaters need it once to fetch the new launcher, which then downloads the
# large JAR from Releases on the next `polar upgrade`.
git -C "$RELEASE_DIR" add install.sh install.bat bin/polar bin/polar.cmd bin/dlc bin/dlc.cmd README.md
if ! git -C "$RELEASE_DIR" diff --cached --quiet; then
    git -C "$RELEASE_DIR" commit -m "release: use GitHub Release assets for Polar"
    git -C "$RELEASE_DIR" push origin main
else
    echo "  Launcher files are already current."
fi

echo ""
echo "  [3/3] Uploading the JAR as GitHub Release ${TAG}..."
if ! command -v curl >/dev/null 2>&1; then
    echo "  Error: curl is required to upload the GitHub Release asset." >&2
    exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
    echo "  Error: python3 is required to read GitHub's release response." >&2
    exit 1
fi

# Reuse the credential already used by `git push`. The token is kept in a
# mode-600 temporary curl config and is never printed in the terminal.
if ! CREDENTIALS="$(printf 'protocol=https\nhost=github.com\npath=%s.git\n\n' "$RELEASE_REPO" | git credential fill 2>/dev/null)"; then
    echo "  Error: Git has no saved GitHub credential for release uploads." >&2
    echo "  Sign in with a GitHub token that can write repository contents and releases." >&2
    exit 1
fi
GITHUB_TOKEN="$(printf '%s\n' "$CREDENTIALS" | sed -n 's/^password=//p')"
unset CREDENTIALS
if [ -z "$GITHUB_TOKEN" ]; then
    echo "  Error: The saved GitHub credential did not provide a token." >&2
    exit 1
fi
AUTH_CONFIG="$WORK_DIR/github-auth.conf"
printf 'silent\nshow-error\nheader = "Authorization: Bearer %s"\nheader = "Accept: application/vnd.github+json"\nheader = "X-GitHub-Api-Version: 2026-03-10"\n' \
    "$GITHUB_TOKEN" > "$AUTH_CONFIG"
unset GITHUB_TOKEN

python3 - "$TAG" "$SOURCE_COMMIT" > "$WORK_DIR/release.json" <<'PY'
import json
import sys

tag, commit = sys.argv[1:]
print(json.dumps({
    "tag_name": tag,
    "target_commitish": "main",
    "name": f"Polar {tag}",
    "body": f"Polar build from source commit {commit}.",
    "draft": False,
    "prerelease": False,
}))
PY

RESPONSE="$(curl --config "$AUTH_CONFIG" -sS -X POST \
    -H 'Content-Type: application/json' \
    --data-binary "@$WORK_DIR/release.json" "$API_URL")"
UPLOAD_URL="$(printf '%s' "$RESPONSE" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("upload_url", "").split("{", 1)[0])')" || true
if [ -z "$UPLOAD_URL" ]; then
    MESSAGE="$(printf '%s' "$RESPONSE" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("message", "unknown API response"))' 2>/dev/null || true)"
    echo "  Error: Could not create GitHub Release (${MESSAGE:-invalid response})." >&2
    exit 1
fi

UPLOAD_RESPONSE="$(curl --config "$AUTH_CONFIG" -sS -X POST \
    -H 'Content-Type: application/octet-stream' \
    --data-binary "@$JAR_PATH" \
    "${UPLOAD_URL}?name=dlc.jar")"
ASSET_STATE="$(printf '%s' "$UPLOAD_RESPONSE" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("state", ""))' 2>/dev/null || true)"
if [ "$ASSET_STATE" != "uploaded" ]; then
    MESSAGE="$(printf '%s' "$UPLOAD_RESPONSE" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("message", "invalid upload response"))' 2>/dev/null || true)"
    echo "  Error: GitHub did not confirm the JAR upload (${MESSAGE:-unknown error})." >&2
    exit 1
fi

echo "  Published ${TAG} ($(du -h "$JAR_PATH" | awk '{print $1}'))."
echo "  Existing installs may need one bootstrap update: run 'polar upgrade' twice."
echo "  The first run refreshes the updater; the second downloads the Release asset."
echo ""
