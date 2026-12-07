import os
import socket
import struct

PROXY_HOST = "127.0.0.1"
PROXY_PORT = 1080

STUN_HOST = "stun.l.google.com"
STUN_PORT = 19302


def build_stun_binding_request() -> tuple[bytes, bytes]:
    """Builds a standard 20-byte RFC 5389 STUN Binding Request."""
    msg_type = 0x0001       # Binding Request
    msg_length = 0x0000     # No attributes
    magic_cookie = 0x2112A442
    transaction_id = os.urandom(12)
    header = struct.pack("!HHI12s", msg_type, msg_length, magic_cookie, transaction_id)
    return header, transaction_id


def parse_stun_xor_mapped_address(data: bytes, expected_tx_id: bytes) -> tuple[str, int]:
    """Extracts the relayed exit IP and port from the STUN response."""
    msg_type, msg_length, magic_cookie, tx_id = struct.unpack("!HHI12s", data[:20])
    if msg_type != 0x0101 or tx_id != expected_tx_id:
        raise ValueError("Invalid or mismatched STUN Binding Response")

    pos = 20
    while pos < 20 + msg_length:
        attr_type, attr_len = struct.unpack("!HH", data[pos:pos + 4])
        attr_val = data[pos + 4:pos + 4 + attr_len]
        if attr_type == 0x0020 and attr_val[1] == 0x01:  # XOR-MAPPED-ADDRESS (IPv4)
            xport, xip = struct.unpack("!HI", attr_val[2:8])
            port = xport ^ (magic_cookie >> 16)
            ip = socket.inet_ntoa(struct.pack("!I", xip ^ magic_cookie))
            return ip, port
        pos += 4 + ((attr_len + 3) & ~3)

    raise ValueError("XOR-MAPPED-ADDRESS not found in STUN response")


def socks5_udp_associate(tcp_sock: socket.socket) -> tuple[str, int]:
    """Performs RFC 1928 SOCKS5 No-Auth + UDP_ASSOCIATE handshake."""
    # 1. Greeting: VER=5, NMETHODS=1, METHOD=0 (No Auth)
    tcp_sock.sendall(b"\x05\x01\x00")
    resp = tcp_sock.recv(2)
    if resp != b"\x05\x00":
        raise RuntimeError(f"SOCKS5 auth failed: {resp!r}")

    # 2. UDP_ASSOCIATE request: VER=5, CMD=3 (UDP_ASSOCIATE), RSV=0, ATYP=1 (IPv4 0.0.0.0:0)
    tcp_sock.sendall(b"\x05\x03\x00\x01\x00\x00\x00\x00\x00\x00")
    hdr = tcp_sock.recv(4)
    if len(hdr) < 4 or hdr[1] != 0x00:
        raise RuntimeError(f"SOCKS5 UDP_ASSOCIATE failed: {hdr!r}")

    atyp = hdr[3]
    if atyp == 0x01:  # IPv4
        bnd_ip = socket.inet_ntoa(tcp_sock.recv(4))
    elif atyp == 0x03:  # Domain
        length = tcp_sock.recv(1)[0]
        bnd_ip = tcp_sock.recv(length).decode("ascii")
    elif atyp == 0x04:  # IPv6
        bnd_ip = socket.inet_ntop(socket.AF_INET6, tcp_sock.recv(16))
    else:
        raise RuntimeError(f"Unsupported ATYP: {atyp}")

    bnd_port = struct.unpack("!H", tcp_sock.recv(2))[0]
    if bnd_ip in ("0.0.0.0", "::"):
        bnd_ip = PROXY_HOST
    return bnd_ip, bnd_port


def test_socks5_udp():
    tcp_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    tcp_sock.settimeout(15.0)
    udp_sock.settimeout(15.0)

    try:
        # 1. Open SOCKS5 TCP control channel & request UDP_ASSOCIATE
        tcp_sock.connect((PROXY_HOST, PROXY_PORT))
        relay_ip, relay_port = socks5_udp_associate(tcp_sock)
        print(f"SOCKS5 UDP_ASSOCIATE bound at {relay_ip}:{relay_port}")

        # 2. Wrap STUN Binding Request in SOCKS5 UDP header (ATYP=0x03 Domain)
        stun_req, tx_id = build_stun_binding_request()
        host_bytes = STUN_HOST.encode("ascii")
        socks5_udp_pkt = (
            b"\x00\x00\x00\x03"
            + struct.pack("!B", len(host_bytes))
            + host_bytes
            + struct.pack("!H", STUN_PORT)
            + stun_req
        )

        print(f"Sending STUN UDP packet via {relay_ip}:{relay_port} -> {STUN_HOST}:{STUN_PORT}...")
        udp_sock.sendto(socks5_udp_pkt, (relay_ip, relay_port))

        # 3. Receive SOCKS5 UDP response & strip SOCKS5 header
        raw_resp, _ = udp_sock.recvfrom(2048)
        resp_atyp = raw_resp[3]
        if resp_atyp == 0x01:
            payload = raw_resp[10:]
        elif resp_atyp == 0x03:
            dlen = raw_resp[4]
            payload = raw_resp[7 + dlen:]
        elif resp_atyp == 0x04:
            payload = raw_resp[22:]
        else:
            raise RuntimeError(f"Unknown response ATYP: {resp_atyp}")

        exit_ip, exit_port = parse_stun_xor_mapped_address(payload, tx_id)
        print("SUCCESS! SOCKS5 UDP over DTLS relay is working.")
        print(f"Relayed Exit IP:Port : {exit_ip}:{exit_port}")
    except Exception as e:
        print(f"FAILED: {e}")
    finally:
        udp_sock.close()
        tcp_sock.close()


if __name__ == "__main__":
    test_socks5_udp()

