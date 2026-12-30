"""Local integration smoke test. Uses only loopback and a generated tone."""
import base64
import http.client
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

root = Path(__file__).resolve().parents[1]
server = subprocess.Popen([sys.executable, 'desktop/host.py', '--bind', '127.0.0.1',
                           '--format', 'lavfi', '--device', 'sine=frequency=440', '--pin'],
                          cwd=root, stdin=subprocess.PIPE, stdout=subprocess.PIPE, start_new_session=True)
try:
    server.stdin.write(b'1234\n')
    server.stdin.flush()
    assert b'Listening' in server.stdout.readline()
    addr = '127.0.0.1'
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as discovery:
        discovery.settimeout(3)
        discovery.sendto(b'WIFI_AUDIO_DISCOVER_21', (addr, 50007))
        assert discovery.recv(128).startswith(b'WIFI_AUDIO_HOST_21 ')
    with socket.create_connection((addr, 50006), 4) as client:
        client.sendall(b'\x040000\0')
        assert client.recv(1) == b'\0'
    with socket.create_connection((addr, 50006), 4) as client:
        client.sendall(b'\x041234\0')
        stream = client.makefile('rb')
        assert stream.read(1) == b'\1'
        assert abs(struct.unpack('>Q', stream.read(8))[0] - time.time()*1000) < 3000
        ts, n = struct.unpack('>QI', stream.read(12))
        assert n == 1024 and any(stream.read(n))
        for path, magic in [('/stream', b'RIFF'), ('/opus', b'OggS')]:
            for auth in (False, True):
                web = http.client.HTTPConnection(addr, 8080, timeout=6)
                credentials = 'Basic ' + base64.b64encode(b'audio:1234').decode()
                web.request('GET', path, headers={'Authorization': credentials} if auth else {})
                response = web.getresponse()
                assert response.status == (200 if auth else 401)
                if auth:
                    data = response.read(2048)
                    assert data.startswith(magic)
                    if path == '/opus':
                        assert b'OpusHead' in data
                response.close()
                web.close()
    print('Discovery, PINs, native frames, WAV and Opus passed')
finally:
    server.terminate()
    server.wait(timeout=5)
