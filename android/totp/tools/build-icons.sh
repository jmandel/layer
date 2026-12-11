#!/usr/bin/env bash
# Build the offline issuer-logo pack for the Codes TOTP app from aegis-icons.
#
# Usage: totp/tools/build-icons.sh [--tag RELEASE_TAG] [--size PX] [--force]
#   --tag    aegis-icons release tag (default: latest release)
#   --size   output edge in px (default 96)
#   --force  re-rasterise every icon even if the build stamp matches
#
# Output (committed with the app): totp/src/main/assets/icons/
#   <name>.webp               one lossless WebP per primary icon
#   index.json                normalised alias -> file name
#   LICENSE-aegis-icons.txt   CC0 licence of the pack
# Scratch: ~/hobby/.agent-scratch/aegis-icons/<tag>/ (download is reused on rerun).
# Needs: gh (or curl), python3, rsvg-convert, magick.
set -euo pipefail

TAG="" SIZE=96 FORCE=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tag) TAG="$2"; shift 2 ;;
    --size) SIZE="$2"; shift 2 ;;
    --force) FORCE=(--force); shift ;;
    -h|--help) sed -n '2,15p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

TOOLS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$TOOLS/../src/main/assets/icons"
REPO="aegis-icons/aegis-icons"
API="https://api.github.com/repos/$REPO"

if [[ -z "$TAG" ]]; then
  if command -v gh >/dev/null; then
    TAG="$(gh release view -R "$REPO" --json tagName -q .tagName)"
  else
    TAG="$(curl -fsSL "$API/releases/latest" | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["tag_name"])')"
  fi
fi
[[ "$TAG" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "suspicious tag: $TAG" >&2; exit 1; }

WORK="$HOME/hobby/.agent-scratch/aegis-icons/$TAG"
DL="$WORK/download"
mkdir -p "$WORK"

if [[ ! -s "$DL/aegis-icons.zip" || ! -s "$DL/LICENSE.md" ]]; then
  rm -rf "$DL"; mkdir "$DL"
  echo "downloading aegis-icons $TAG ..."
  if command -v gh >/dev/null; then
    gh release download "$TAG" -R "$REPO" -p aegis-icons.zip -D "$DL"
    gh api "repos/$REPO/contents/LICENSE.md?ref=$TAG" -H "Accept: application/vnd.github.raw" > "$DL/LICENSE.md"
  else
    curl -fsSL -o "$DL/aegis-icons.zip" "https://github.com/$REPO/releases/download/$TAG/aegis-icons.zip"
    curl -fsSL -o "$DL/LICENSE.md" "https://raw.githubusercontent.com/$REPO/$TAG/LICENSE.md"
  fi
fi

cd "$WORK"   # keep cwd away from both the repo and the extracted data
python3 -I "$TOOLS/build_icons.py" \
  --zip "$DL/aegis-icons.zip" --license "$DL/LICENSE.md" \
  --extract-dir "$WORK/extract" --stamp "$WORK/build-stamp" \
  --out "$OUT" --tag "$TAG" --size "$SIZE" "${FORCE[@]}"
rm -rf "$WORK/extract"
