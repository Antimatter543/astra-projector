#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
target=$(bash tools/connect.sh "${1:-5555}")
mkdir -p private
out=$(mktemp -d "private/$(date +%F-%H%M%S).XXXXXX")
read_device() { timeout 30 adb -P 5041 -s "$target" shell "$@"; }
# Expand the property names on Android.
# shellcheck disable=SC2016
read_device 'id; getenforce; cat /proc/device-tree/compatible | tr "\000" " "; echo
for k in ro.build.fingerprint ro.build.version.security_patch ro.boot.verifiedbootstate ro.boot.flash.locked ro.boot.vbmeta.device_state ro.adb.secure init.svc.qw persist.adb.tls_server.enable; do echo "$k=$(getprop "$k")"; done' > "$out/device.txt"
read_device 'pm list packages -f -i -U' > "$out/packages.txt"
read_device 'pm list packages -u' > "$out/all.txt"
read_device 'ps -A' > "$out/processes.txt"
read_device 'ip route; ss -tun' > "$out/network.txt"
read_device 'dpm list-owners; settings get secure enabled_accessibility_services; settings get secure enabled_notification_listeners' > "$out/policy.txt"
read_device 'sha256sum /system/bin/qw /product/app/EventUploadService/*.apk /product/app/StoreOs_QZ/*.apk' > "$out/hashes.txt"
grep -q '^package:.*=local.astra.settings ' "$out/packages.txt"
grep -q 'allwinner,h726' "$out/device.txt"
grep -q 'uid=' "$out/device.txt"
echo "Verified inventory in $out"
