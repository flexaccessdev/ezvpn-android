"""The split-DNS responder of the e2e tests (scripts/e2e.sh): the DNS server
the test profile names, on the site server's tunnel address, so a query only
reaches it through the tunnel. It answers names under the zone with the site's
addresses, refuses everything else (REFUSED), and logs each query's name, so a
test can see which names the app's in-tunnel forwarder sent here and which it
sent to the network's own resolvers.

Port 53 needs root: scripts/e2e.sh runs this with sudo. It binds with
IP_FREEBIND, so it outlives the TUN device carrying its address across a
server restart.

    python3 -I scripts/e2e/dns.py <log> <pid file> <zone> <bind address> <A answer> <AAAA answer>

It writes its pid to <pid file> once listening, so the script can stop it as
root.
"""

import ipaddress
import os
import socket
import struct
import sys

log_path, pid_path, zone, bind, answer4, answer6 = sys.argv[1:7]
zone = zone.lower().strip(".")
IP_FREEBIND = 15

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.setsockopt(socket.SOL_IP, IP_FREEBIND, 1)
sock.bind((bind, 53))
log = open(log_path, "a", buffering=1)
with open(pid_path, "w") as f:
    f.write(f"{os.getpid()}\n")
log.write(f"listening on {bind}:53 for {zone}\n")


def question(packet):
    """(name, qtype, end offset of the question) of the first question."""
    labels, i = [], 12
    while packet[i]:
        length = packet[i]
        labels.append(packet[i + 1 : i + 1 + length].decode("ascii", "replace"))
        i += 1 + length
    qtype = struct.unpack("!H", packet[i + 1 : i + 3])[0]
    return ".".join(labels).lower(), qtype, i + 5


while True:
    packet, peer = sock.recvfrom(4096)
    try:
        name, qtype, end = question(packet)
    except (IndexError, struct.error):
        continue
    log.write(f"query {name} type {qtype} from {peer[0]}\n")
    in_zone = name == zone or name.endswith("." + zone)
    records = []
    if in_zone and qtype == 1:
        records.append((1, ipaddress.IPv4Address(answer4).packed))
    elif in_zone and qtype == 28:
        records.append((28, ipaddress.IPv6Address(answer6).packed))
    # QR, RD, RA; RCODE 0 in the zone (an empty answer for other types), 5
    # (REFUSED) outside it.
    flags = 0x8180 | (0 if in_zone else 5)
    header = packet[:2] + struct.pack("!HHHHH", flags, 1, len(records), 0, 0)
    answers = b"".join(
        struct.pack("!HHHIH", 0xC00C, rtype, 1, 30, len(data)) + data for rtype, data in records
    )
    sock.sendto(header + packet[12:end] + answers, peer)
