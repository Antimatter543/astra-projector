#!/bin/bash
# Register a per-user KDE application menu shortcut. No background service.
set -euo pipefail
cd "$(dirname "$0")"
dir="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$dir"
file="$dir/local.astra.remote.desktop"
if [[ -e "$file" ]] && ! grep -qx 'X-Astra-Lab=true' "$file"; then
  echo "Refusing to overwrite an unrelated shortcut" >&2
  exit 1
fi
[[ $PWD =~ ^/[a-zA-Z0-9._/-]+$ ]] || { echo "Unexpected installation path" >&2; exit 1; }
cat > "$file" <<EOF
[Desktop Entry]
Type=Application
Name=Astra Remote
Comment=Control the HY300 Ultra on ProjectorLab
Exec=$PWD/remote.py
Icon=$PWD/astra.svg
Categories=Network;RemoteAccess;
Terminal=false
X-Astra-Lab=true
EOF
desktop-file-validate "$file"
