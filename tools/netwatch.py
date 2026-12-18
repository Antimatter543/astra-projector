#!/usr/bin/env python3
"""Read-only projector network snitch monitor for the isolated projlab0 AP.

Reads nftables drop counters and optionally tails passive tcpdump frames from
the projector (10.77.42.10) to show every destination IP/port it tries to reach
while the firewall continues dropping 100% of unauthorized traffic.
"""
from __future__ import annotations

import argparse
from collections import Counter
import ipaddress
import re
import subprocess
import sys

PROJLAB_IFACE = "projlab0"
PROJECTOR_IP = "10.77.42.10"
LAPTOP_IP = "10.77.42.1"

_NFT_COUNTER_RE = re.compile(
    r"counter packets (\d+) bytes (\d+)"
)
_TCPDUMP_IP_RE = re.compile(
    r"^(?P<ts>\d{2}:\d{2}:\d{2}(?:\.\d+)?)\s+IP6?\s+"
    r"(?P<src>[^\s>]+)\s+>\s+(?P<dst>[^\s:]+):\s*(?P<detail>.*)$"
)


def parse_nft_counters(nft_text: str) -> dict[str, int | bool]:
    """Parse key drop counters and media port state from `nft list table inet projector_lab`."""
    stats: dict[str, int | bool] = {
        "ipv6_drop_packets": 0,
        "ipv6_drop_bytes": 0,
        "inbound_drop_packets": 0,
        "inbound_drop_bytes": 0,
        "forward_out_drop_packets": 0,
        "forward_out_drop_bytes": 0,
        "forward_in_drop_packets": 0,
        "forward_in_drop_bytes": 0,
        "media_port_open": False,
        "media_port": 0,
    }
    in_chain = ""
    for raw in nft_text.splitlines():
        line = raw.strip()
        if line.startswith("chain "):
            in_chain = line.split()[1]
            continue
        if "tcp dport " in line and " accept" in line:
            m_port = re.search(r"tcp dport (\d+)", line)
            if m_port:
                stats["media_port_open"] = True
                stats["media_port"] = int(m_port.group(1))
        m = _NFT_COUNTER_RE.search(line)
        if not m:
            continue
        pkts, nbytes = int(m.group(1)), int(m.group(2))
        if in_chain == "inbound" and "meta nfproto ipv6" in line and "drop" in line:
            stats["ipv6_drop_packets"] = pkts
            stats["ipv6_drop_bytes"] = nbytes
        elif in_chain == "inbound" and line.endswith("drop"):
            stats["inbound_drop_packets"] = pkts
            stats["inbound_drop_bytes"] = nbytes
        elif in_chain == "transit" and "iifname" in line and "drop" in line:
            stats["forward_out_drop_packets"] = pkts
            stats["forward_out_drop_bytes"] = nbytes
        elif in_chain == "transit" and "oifname" in line and "drop" in line:
            stats["forward_in_drop_packets"] = pkts
            stats["forward_in_drop_bytes"] = nbytes
    return stats


def _split_host_port(endpoint: str) -> tuple[str, int | None]:
    parts = endpoint.rsplit(".", 1)
    if len(parts) == 2 and parts[1].isdigit():
        return parts[0], int(parts[1])
    return endpoint, None


def classify_packet_line(line: str, allowed_media_port: int = 18443) -> dict | None:
    """Parse and classify a single `tcpdump -nn -l` line emitted by the projector."""
    m = _TCPDUMP_IP_RE.match(line.strip())
    if not m:
        return None
    src_host, src_port = _split_host_port(m.group("src"))
    dst_host, dst_port = _split_host_port(m.group("dst"))
    detail = m.group("detail")

    if src_host != PROJECTOR_IP and not src_host.startswith("fe80::"):
        return None

    # Ignore normal authorized lab traffic (DHCP & pinned TLS media port)
    if dst_port == 67 and src_port == 68 and dst_host in (LAPTOP_IP, "255.255.255.255"):
        return None
    if dst_host == LAPTOP_IP and dst_port == allowed_media_port:
        return None

    category = "BLOCKED_EXTERNAL"
    try:
        ip_obj = ipaddress.ip_address(dst_host)
        if ip_obj.version == 6:
            category = "BLOCKED_IPV6"
        elif ip_obj.is_multicast or dst_host.endswith(".255") or dst_host == "255.255.255.255":
            if dst_port == 1900:
                category = "MULTICAST_SSDP"
            elif dst_port == 5353:
                category = "MULTICAST_MDNS"
            else:
                category = "MULTICAST_OTHER"
        elif dst_port == 53:
            category = "BLOCKED_DNS"
        elif dst_host == LAPTOP_IP:
            category = "BLOCKED_LAPTOP_PORT"
        elif ip_obj.is_private or ip_obj in ipaddress.ip_network("100.64.0.0/10"):
            category = "BLOCKED_LAN_OR_VPN"
        else:
            category = "BLOCKED_INTERNET"
    except ValueError:
        category = "BLOCKED_OTHER"

    return {
        "ts": m.group("ts"),
        "src": f"{src_host}:{src_port}" if src_port is not None else src_host,
        "dst_host": dst_host,
        "dst_port": dst_port,
        "dst": f"{dst_host}:{dst_port}" if dst_port is not None else dst_host,
        "category": category,
        "detail": detail[:120],
    }


def read_nft_snapshot() -> dict[str, int | bool]:
    proc = subprocess.run(
        ["nft", "list", "table", "inet", "projector_lab"],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(proc.stderr.strip() or "projector_lab nftables table not loaded (run with sudo?)")
    return parse_nft_counters(proc.stdout)


def print_snapshot(stats: dict[str, int | bool]) -> None:
    print("ProjectorLab nftables isolation counters:")
    print(f"  Inbound IPv6 dropped:         {stats["ipv6_drop_packets"]} pkts ({stats["ipv6_drop_bytes"]} B)")
    print(f"  Inbound unauthorized dropped: {stats["inbound_drop_packets"]} pkts ({stats["inbound_drop_bytes"]} B)")
    print(f"  Forward out (escape) dropped: {stats["forward_out_drop_packets"]} pkts ({stats["forward_out_drop_bytes"]} B)")
    print(f"  Forward in dropped:           {stats["forward_in_drop_packets"]} pkts ({stats["forward_in_drop_bytes"]} B)")
    if stats["media_port_open"]:
        print(f"  Direct TLS media port:        OPEN on 10.77.42.1:{stats["media_port"]} (projector only)")
    else:
        print("  Direct TLS media port:        CLOSED (lab ADB-only mode)")


def run_live(hide_multicast: bool, allowed_media_port: int, count: int) -> int:
    cmd = [
        "tcpdump", "-l", "-nn", "-i", PROJLAB_IFACE,
        "src", "host", PROJECTOR_IP, "or", "ip6",
    ]
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    counts: Counter[tuple[str, str]] = Counter()
    seen = 0
    print(f"Watching blocked projector traffic on {PROJLAB_IFACE} (Ctrl+C to stop)...", flush=True)
    try:
        assert proc.stdout is not None
        for line in proc.stdout:
            ev = classify_packet_line(line, allowed_media_port=allowed_media_port)
            if ev is None:
                continue
            if hide_multicast and ev["category"].startswith("MULTICAST_"):
                continue
            counts[(ev["category"], ev["dst"])] += 1
            print(f"[{ev["ts"]}] {ev["category"]:20s} -> {ev["dst"]:24s} {ev["detail"]}", flush=True)
            seen += 1
            if count > 0 and seen >= count:
                break
    except KeyboardInterrupt:
        pass
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
    if counts:
        print("\nTop blocked destinations observed:")
        for (cat, dst), n in counts.most_common(15):
            print(f"  {n:5d}x  {cat:20s}  {dst}")
    else:
        print("\nNo unauthorized outbound packets observed during capture.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true", help="Stream live blocked packets via passive tcpdump (needs root/cap_net_raw)")
    parser.add_argument("--hide-multicast", action="store_true", help="Hide local SSDP/mDNS multicast chatter in --live mode")
    parser.add_argument("--media-port", type=int, default=18443, help="Authorized Direct-TLS port to exclude from alerts")
    parser.add_argument("--count", type=int, default=0, help="Stop after N matched events (0 = unlimited)")
    args = parser.parse_args()

    try:
        stats = read_nft_snapshot()
        print_snapshot(stats)
    except RuntimeError as exc:
        print(f"Snapshot unavailable: {exc}", file=sys.stderr)
        if not args.live:
            return 1

    if args.live:
        return run_live(args.hide_multicast, args.media_port, args.count)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
