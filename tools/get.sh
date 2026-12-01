#!/usr/bin/env bash
# One-line installer for people without a checkout: fetches tools/install.sh (and the TCL helper)
# and runs it with the APK from the latest release.
#
# Fork (f4cker/aerial-tv): the scripts come from this fork on GitHub only, and install.sh downloads
# the fork's APKs. aerial.qust.me's /install.sh is the original's copy of this file (deployed by
# the original's tools/deploy-site.sh) and installs the original, signed differently; with
# AERIAL_UPSTREAM=1 this script fetches the original's scripts too, which install the original.
#
#   curl -fsSL https://raw.githubusercontent.com/f4cker/aerial-tv/main/tools/get.sh | TV=<tv-ip> bash
#   curl -fsSL .../install.sh | KEEP_ADB=1 TV=<tv-ip> bash      # TVs that switch ADB off (Xiaomi)
#   curl -fsSL .../install.sh | TV=<tv-ip> bash -s guard        # firmwares that refuse launchers
#   curl -fsSL .../install.sh | TV=<tv-ip> bash -s repair       # Home opens the TV's launcher again
#   curl -fsSL .../install.sh | TV=<tv-ip> bash -s restore      # give Home back to the TV's launcher
#   (Android 4.0-4.4 gets Aerial Lite by itself; `bash -s lite` asks for it and is refused on 5.0+)
#
# Needs curl, unzip and python3 (TCL only). If adb is not installed, Google's platform-tools are
# downloaded into ~/.cache/aerial and used from there.
set -euo pipefail
: "${TV:?set TV to the TV IP address, e.g. curl ... | TV=192.168.1.20 bash}"
REPO=f4cker/aerial-tv
[ "${AERIAL_UPSTREAM:-0}" = 1 ] && REPO=pengchujin/aerial-tv
REF="${AERIAL_REF:-main}"
RAW="https://raw.githubusercontent.com/$REPO/$REF"
SITE=https://aerial.qust.me

if ! command -v adb >/dev/null; then
  case "$(uname -s)" in
    Darwin) os=darwin ;;
    Linux) os=linux ;;
    *) echo "No adb found. Install Android platform-tools, then run again." >&2; exit 1 ;;
  esac
  cache="${XDG_CACHE_HOME:-$HOME/.cache}/aerial"
  if [ ! -x "$cache/platform-tools/adb" ]; then
    echo "adb not found; downloading Android platform-tools into $cache"
    mkdir -p "$cache"
    curl -fL --progress-bar -o "$cache/platform-tools.zip" "https://dl.google.com/android/repository/platform-tools-latest-$os.zip"
    unzip -q -o "$cache/platform-tools.zip" -d "$cache"
    rm -f "$cache/platform-tools.zip"
  fi
  export PATH="$cache/platform-tools:$PATH"
fi

dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
mkdir -p "$dir/tools"
for f in install.sh restore.sh tcast-push.py; do
  # The site has the original's main scripts as of its last release; the fork's, and another ref,
  # come from GitHub only.
  { [ -z "${AERIAL_REF:-}" ] && [ "${AERIAL_UPSTREAM:-0}" = 1 ] && curl -fsSL --connect-timeout 10 "$SITE/tools/$f" -o "$dir/tools/$f"; } \
    || curl -fsSL --connect-timeout 10 "$RAW/tools/$f" -o "$dir/tools/$f"
done
chmod +x "$dir/tools/"*.sh "$dir/tools/tcast-push.py"

if [ "${1:-}" = restore ]; then
  shift
  "$dir/tools/restore.sh" "$@"
else
  "$dir/tools/install.sh" "$@"
fi
