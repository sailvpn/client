
import socket, socks, struct, time

# Route through SOCKS5 proxy
socks.set_default_proxy(socks.SOCKS5, '127.0.0.1', 1080)
socket.socket = socks.socksocket

# NTP packet (request)
ntp = b'\x1b' + 47 * b'\x00'

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.settimeout(5)

try:
    sock.sendto(ntp, ('pool.ntp.org', 123))
    data, addr = sock.recvfrom(1024)
    print(f'✓ Received {len(data)} bytes from NTP server — UDP relay works!')
except socket.timeout:
    print('✗ Timeout — check proxy logs: tail -f app.log')
except Exception as e:
    print(f'✗ Error: {e}')
finally:
    sock.close()