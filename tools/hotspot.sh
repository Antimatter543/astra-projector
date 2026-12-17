#!/bin/bash
set -euo pipefail
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
umask 077
(( EUID == 0 )) || { echo "Run as administrator"; exit 1; }
base=$(cd "$(dirname "$0")/.." && pwd)
dir=$(mktemp -d /tmp/projector-iw.XXXXXXXX)
ap=projlab0
profile=ProjectorLab
media_rule=""
if [[ ${1:-} == "--media" ]]; then
  media_port=${2:-18443}
  [[ $media_port =~ ^[1-9][0-9]{0,4}$ ]] && ((media_port >= 1024 && media_port <= 65535)) || { echo "Invalid media port" >&2; exit 2; }
  media_rule="add rule inet projector_lab inbound iifname \"projlab0\" ip saddr 10.77.42.10 ip daddr 10.77.42.1 tcp dport ${media_port} ct state new,established accept"
elif [[ -n ${1:-} ]]; then
  echo "Usage: $0 [--media [PORT]]" >&2; exit 2
fi
rules=0 created=0 configured=0
cleanup() {
  set +e
  if [[ -n ${dhcp_pid:-} ]]; then kill "$dhcp_pid" 2>/dev/null; wait "$dhcp_pid"; fi
  if (( configured )); then nmcli connection delete "$profile"; fi
  if (( created )); then "$iw" dev "$ap" del; fi
  if (( rules )) && ! ip link show "$ap" >/dev/null 2>&1; then nft delete table inet projector_lab; fi
  cd / || return
  rm -rf -- "${dir:?}"
}
trap cleanup EXIT
trap 'exit 0' INT TERM
cd "$dir"
if ! iw=$(command -v iw); then
cp "$base/private/iw_6.7-1build1_amd64.deb" iw.deb
echo '0765ce9fbf01b421be44333926648bcef433003979fd6416dd51a649a6734fd0  iw.deb' | sha256sum -c -
dpkg-deb -x iw.deb .
iw="$dir/usr/sbin/iw"
fi
"$iw" --version
"$iw" phy phy0 info >/dev/null
if ip link show "$ap" 2>/dev/null || nmcli connection show "$profile" 2>/dev/null || nft list table inet projector_lab 2>/dev/null; then exit 1; fi
nft -f - <<RULES
create table inet projector_lab
add chain inet projector_lab inbound { type filter hook input priority -50; policy accept; }
add rule inet projector_lab inbound iifname "projlab0" meta nfproto ipv6 counter drop
add rule inet projector_lab inbound iifname "projlab0" ip daddr { 255.255.255.255, 10.77.42.1 } udp sport 68 udp dport 67 accept
add rule inet projector_lab inbound iifname "projlab0" ip daddr 10.77.42.1 ct state established ct direction reply accept
${media_rule}
add rule inet projector_lab inbound iifname "projlab0" counter drop
add chain inet projector_lab transit { type filter hook forward priority -50; policy accept; }
add rule inet projector_lab transit iifname "projlab0" counter drop
add rule inet projector_lab transit oifname "projlab0" counter drop
RULES
rules=1
# Create a distinct station first. NetworkManager switches it to AP mode.
mac="02:$(openssl rand -hex 5 | sed 's/../&:/g;s/:$//')"
"$iw" phy phy0 interface add "$ap" type managed addr "$mac"
created=1
udevadm settle
export LC_ALL=C
for ((attempt=0; attempt<60; attempt++)); do
  state=$(nmcli -g GENERAL.STATE device show "$ap" 2>/dev/null || true)
  [[ $state == 30* ]] && break
  sleep 0.25
done
if [[ $state != 30* ]]; then
  echo "Hotspot interface failed to become ready ($state)." >&2
  journalctl -b -u NetworkManager -u wpa_supplicant --since '30 seconds ago' --no-pager | grep -F "$ap" | tail -12 >&2
  exit 1
fi
key=$(openssl rand -hex 8)
nmcli connection add save no type wifi ifname "$ap" con-name "$profile" ssid "$profile" autoconnect no wifi.mode ap wifi.cloned-mac-address "$mac" wifi.band bg wifi.channel 1 wifi-sec.key-mgmt wpa-psk wifi-sec.proto rsn wifi-sec.psk "$key" ipv4.method manual ipv4.addresses 10.77.42.1/24 ipv4.never-default yes ipv6.method disabled
configured=1
nmcli -w 20 connection up "$profile" ifname "$ap"
ip route show default | grep 'dev wlp2s0'
"$iw" dev "$ap" info | grep 'type AP'
nft list table inet projector_lab
dnsmasq --keep-in-foreground --conf-file=/dev/null --port=0 --interface="$ap" --bind-interfaces --dhcp-range=10.77.42.10,10.77.42.10,255.255.255.0,1h --dhcp-option=3 --dhcp-option=6 --leasefile-ro --log-dhcp --log-facility=- --pid-file= &
dhcp_pid=$!
sleep 1
kill -0 "$dhcp_pid"
ip -4 addr show dev "$ap" | grep -F '10.77.42.1/24'
ip route get 10.77.42.10 | grep -F "dev $ap "
nft list chain inet projector_lab transit | grep -F 'iifname "projlab0"' | grep -w drop
printf 'Network ProjectorLab   Password %s\nKeep this window open. Ctrl+C stops the hotspot.\n' "$key"
wait "$dhcp_pid"
