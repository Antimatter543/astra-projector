#!/usr/bin/env python3
"""Offline unit tests for tools/netwatch.py."""
import sys
from pathlib import Path
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import netwatch


SAMPLE_NFT = """
table inet projector_lab {
    chain inbound {
        type filter hook input priority -50; policy accept;
        iifname "projlab0" meta nfproto ipv6 counter packets 3 bytes 240 drop
        iifname "projlab0" ip daddr { 10.77.42.1, 255.255.255.255 } udp sport 68 udp dport 67 accept
        iifname "projlab0" ip daddr 10.77.42.1 ct state established ct direction reply accept
        iifname "projlab0" ip saddr 10.77.42.10 ip daddr 10.77.42.1 tcp dport 18443 ct state established,new accept
        iifname "projlab0" counter packets 206 bytes 98910 drop
    }
    chain transit {
        type filter hook forward priority -50; policy accept;
        iifname "projlab0" counter packets 4 bytes 256 drop
        oifname "projlab0" counter packets 1 bytes 64 drop
    }
}
"""


class NetwatchTest(unittest.TestCase):
    def test_parse_nft_counters(self):
        st = netwatch.parse_nft_counters(SAMPLE_NFT)
        self.assertEqual(st["ipv6_drop_packets"], 3)
        self.assertEqual(st["inbound_drop_packets"], 206)
        self.assertEqual(st["inbound_drop_bytes"], 98910)
        self.assertEqual(st["forward_out_drop_packets"], 4)
        self.assertEqual(st["forward_in_drop_packets"], 1)
        self.assertTrue(st["media_port_open"])
        self.assertEqual(st["media_port"], 18443)

    def test_classify_packet_lines(self):
        # Authorized DHCP & TLS port are ignored
        self.assertIsNone(netwatch.classify_packet_line(
            "20:57:01.000 IP 10.77.42.10.68 > 255.255.255.255.67: BOOTP/DHCP"
        ))
        self.assertIsNone(netwatch.classify_packet_line(
            "20:57:01.000 IP 10.77.42.10.50123 > 10.77.42.1.18443: Flags [S]"
        ))
        # SSDP multicast
        ev = netwatch.classify_packet_line(
            "20:57:32.220 IP 10.77.42.10.46701 > 239.255.255.250.1900: UDP, length 331"
        )
        self.assertEqual(ev["category"], "MULTICAST_SSDP")
        # External C2 / internet attempt
        ev2 = netwatch.classify_packet_line(
            "20:57:33.100 IP 10.77.42.10.41000 > 1.1.1.1.443: Flags [S]"
        )
        self.assertEqual(ev2["category"], "BLOCKED_INTERNET")
        self.assertEqual(ev2["dst"], "1.1.1.1:443")
        # DNS attempt
        ev3 = netwatch.classify_packet_line(
            "20:57:34.100 IP 10.77.42.10.41001 > 8.8.8.8.53: UDP"
        )
        self.assertEqual(ev3["category"], "BLOCKED_DNS")
        # Tailscale/LAN probe
        ev4 = netwatch.classify_packet_line(
            "20:57:35.100 IP 10.77.42.10.41002 > 100.64.1.5.22: Flags [S]"
        )
        self.assertEqual(ev4["category"], "BLOCKED_LAN_OR_VPN")
        # Unauthorized laptop port
        ev5 = netwatch.classify_packet_line(
            "20:57:36.100 IP 10.77.42.10.41003 > 10.77.42.1.22: Flags [S]"
        )
        self.assertEqual(ev5["category"], "BLOCKED_LAPTOP_PORT")


if __name__ == "__main__":
    unittest.main()
