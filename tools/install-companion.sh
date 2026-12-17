#!/bin/bash
# Register a per-user application menu shortcut for Astra Media Companion. No background service.
set -euo pipefail
cd "$(dirname "$0")"
dir="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$dir"
file="$dir/local.astra.companion.desktop"
if [[ -e "$file" ]] && ! grep -qx 'X-Astra-Lab=true' "$file"; then
  echo "Refusing to overwrite an unrelated shortcut" >&2
  exit 1
fi
[[ $PWD =~ ^/[a-zA-Z0-9._/-]+$ ]] || { echo "Unexpected installation path" >&2; exit 1; }
cat > "$file" <<EOF
[Desktop Entry]
Type=Application
Name=Astra Media Companion
Comment=Serve approved local movies and shows to HY300 Ultra on ProjectorLab
Exec=$PWD/companion.py
Icon=$PWD/astra.svg
Categories=AudioVideo;Video;
Terminal=false
X-Astra-Lab=true
EOF
desktop-file-validate "$file"
