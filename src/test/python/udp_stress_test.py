import concurrent.futures
import os
import socket
import statistics
import struct
import time

PROXY_HOST = "127.0.0.1"
PROXY_PORT = 1080

# Rotate across multiple public STUN servers to avoid per-IP rate limiting
STUN_TARGETS = [
    ("stun.l.google.com", 19302),
    ("stun.l.google.com", 19302),
    ("stun.l.google.com", 19302),
    ("stun.l.google.com", 19302),
]

NUM_WORKERS = 20
PACKETS_PER_WORKER = 5


def build_stun_binding_request() -> tuple[bytes, bytes]:
    msg_type = 0x0001
    msg_length = 0x0000
    magic_cookie = 0x2112A442
    transaction_id = os.urandom(12)
    header = struct.pack("!HHI12s", msg_type, msg_length, magic_cookie, transaction_id)
    return header, transaction_id


def parse_stun_xor_mapped_address(data: bytes, expected_tx_id: bytes) -> tuple[str, int]:
    if len(data) < 20:
        raise ValueError(f"Short STUN response ({len(data)} bytes)")
    msg_type, msg_length, magic_cookie, tx_id = struct.unpack("!HHI12s", data[:20])
    if msg_type != 0x0101 or tx_id != expected_tx_id:
        raise ValueError("Mismatched STUN Transaction ID (possible session cross-talk!)")

    pos = 20
    while pos < 20 + msg_length:
        attr_type, attr_len = struct.unpack("!HH", data[pos:pos + 4])
        attr_val = data[pos + 4:pos + 4 + attr_len]
        if attr_type == 0x0020 and attr_val[1] == 0x01:
            xport, xip = struct.unpack("!HI", attr_val[2:8])
            port = xport ^ (magic_cookie >> 16)
            ip = socket.inet_ntoa(struct.pack("!I", xip ^ magic_cookie))
            return ip, port
        pos += 4 + ((attr_len + 3) & ~3)

    raise ValueError("XOR-MAPPED-ADDRESS not found")


def socks5_udp_associate(tcp_sock: socket.socket) -> tuple[str, int]:
    tcp_sock.sendall(b"\x05\x01\x00")
    if tcp_sock.recv(2) != b"\x05\x00":
        raise RuntimeError("SOCKS5 auth failed")

    tcp_sock.sendall(b"\x05\x03\x00\x01\x00\x00\x00\x00\x00\x00")
    hdr = tcp_sock.recv(4)
    if len(hdr) < 4 or hdr[1] != 0x00:
        raise RuntimeError(f"UDP_ASSOCIATE failed: {hdr!r}")

    atyp = hdr[3]
    if atyp == 0x01:
        bnd_ip = socket.inet_ntoa(tcp_sock.recv(4))
    elif atyp == 0x03:
        length = tcp_sock.recv(1)[0]
        bnd_ip = tcp_sock.recv(length).decode("ascii")
    elif atyp == 0x04:
        bnd_ip = socket.inet_ntop(socket.AF_INET6, tcp_sock.recv(16))
    else:
        raise RuntimeError(f"Unsupported ATYP: {atyp}")

    bnd_port = struct.unpack("!H", tcp_sock.recv(2))[0]
    if bnd_ip in ("0.0.0.0", "::", "0:0:0:0:0:0:0:0"):
        bnd_ip = PROXY_HOST
    return bnd_ip, bnd_port


def run_worker(worker_id: int) -> dict:
    tcp_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    tcp_sock.settimeout(8.0)
    udp_sock.settimeout(5.0)

    target_host, target_port = STUN_TARGETS[worker_id % len(STUN_TARGETS)]
    host_bytes = target_host.encode("ascii")

    latencies_ms = []
    exit_endpoints = set()
    errors = []

    try:
        tcp_sock.connect((PROXY_HOST, PROXY_PORT))
        relay_ip, relay_port = socks5_udp_associate(tcp_sock)

        for seq in range(PACKETS_PER_WORKER):
            stun_req, tx_id = build_stun_binding_request()
            pkt = (
                b"\x00\x00\x00\x03"
                + struct.pack("!B", len(host_bytes))
                + host_bytes
                + struct.pack("!H", target_port)
                + stun_req
            )

            t0 = time.perf_counter()
            udp_sock.sendto(pkt, (relay_ip, relay_port))
            raw_resp, _ = udp_sock.recvfrom(2048)
            rtt_ms = (time.perf_counter() - t0) * 1000.0

            resp_atyp = raw_resp[3]
            if resp_atyp == 0x01:
                payload = raw_resp[10:]
            elif resp_atyp == 0x03:
                payload = raw_resp[7 + raw_resp[4]:]
            elif resp_atyp == 0x04:
                payload = raw_resp[22:]
            else:
                raise RuntimeError(f"Unknown ATYP {resp_atyp}")

            exit_ip, exit_port = parse_stun_xor_mapped_address(payload, tx_id)
            exit_endpoints.add(f"{exit_ip}:{exit_port}")
            latencies_ms.append(rtt_ms)

    except Exception as e:
        errors.append(f"Worker {worker_id} ({target_host}): {e}")
    finally:
        udp_sock.close()
        tcp_sock.close()

    return {
        "worker_id": worker_id,
        "latencies_ms": latencies_ms,
        "exit_endpoints": exit_endpoints,
        "errors": errors,
    }


def main():
    total_expected = NUM_WORKERS * PACKETS_PER_WORKER
    print(f"Starting concurrent UDP_MUX stress test: {NUM_WORKERS} workers x {PACKETS_PER_WORKER} packets ({total_expected} total)...")

    t_start = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=NUM_WORKERS) as pool:
        futures = [pool.submit(run_worker, i) for i in range(NUM_WORKERS)]
        results = [f.result() for f in concurrent.futures.as_completed(futures)]
    total_sec = time.perf_counter() - t_start

    all_latencies = []
    all_exits = set()
    all_errors = []

    for r in results:
        all_latencies.extend(r["latencies_ms"])
        all_exits.update(r["exit_endpoints"])
        all_errors.extend(r["errors"])

    print("\n--- Stress Test Summary ---")
    print(f"Total Time        : {total_sec:.2f}s")
    print(f"Packets Succeeded : {len(all_latencies)} / {total_expected}")
    print(f"Unique Exit Ports : {len(all_exits)} (expected ~{NUM_WORKERS})")
    if all_latencies:
        all_latencies.sort()
        p95 = all_latencies[int(len(all_latencies) * 0.95) - 1]
        print(f"RTT Min / Avg / P95: {min(all_latencies):.1f} ms / {statistics.mean(all_latencies):.1f} ms / {p95:.1f} ms")
    if all_errors:
        print("\nErrors:")
        for err in all_errors:
            print(f"  - {err}")


if __name__ == "__main__":
    main()
