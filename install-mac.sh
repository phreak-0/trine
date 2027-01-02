#!/bin/bash
# Installs or updates Trine on a Mac: curl -fsSL https://raw.githubusercontent.com/phreak-0/trine/main/install-mac.sh | bash
set -euo pipefail
[ "$(uname -s)" = Darwin ] || { echo "This is for macOS."; exit 1; }
to=/Applications; [ -w "$to" ] || { to="$HOME/Applications"; mkdir -p "$to"; }
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
echo "Getting Trine…"
curl -fL --progress-bar -o "$tmp/trine.tar.gz" https://github.com/phreak-0/trine/releases/latest/download/trine-mac.tar.gz
tar xzf "$tmp/trine.tar.gz" -C "$tmp"
[ -x "$tmp/Trine.app/Contents/MacOS/trine-app" ] || { echo "The download was not complete. Try again."; exit 1; }
rm -rf "$to/Trine.app"; mv "$tmp/Trine.app" "$to/Trine.app"
echo "Trine is in $to."; open "$to/Trine.app"
