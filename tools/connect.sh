#!/bin/bash
set -euo pipefail
host=10.77.42.10
port=${1:-5555}
[[ $port =~ ^[1-9][0-9]{0,4}$ ]] && ((port <= 65535)) || exit 2
ip route get "$host" | grep -q 'dev projlab0 ' || { echo 'Start ProjectorLab first.' >&2; exit 1; }
target="$host:$port"
timeout 12 adb -P 5041 connect "$target" >&2
fingerprint=$(timeout 8 adb -P 5041 -s "$target" shell getprop ro.build.fingerprint | tr -d '\r')
if [[ $fingerprint != 'ADT-3/adt3/adt3:14/Projector_20251031.192727/Projector_20251031.192727:user/release-keys' ]]; then
  echo 'Unexpected firmware. Verify identity manually before continuing.' >&2
  exit 1
fi
echo "$target"
