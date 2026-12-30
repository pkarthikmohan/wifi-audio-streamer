"""WiFi Audio 2.1 desktop host. Python 3.9+ and FFmpeg with libopus."""
import argparse
import base64
import getpass
import queue
import socket
import socketserver
import struct
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

assets = Path(__file__).resolve().parents[1] / 'app/src/main/assets'
peers = {}
lock = threading.Lock()
encoders = threading.BoundedSemaphore(4)
pin = b''


def launch(fn, *args):
    threading.Thread(target=fn, args=args, daemon=True).start()


def discover(sock):
    with sock:
        while True:
            msg, addr = sock.recvfrom(128)
            if msg == b'WIFI_AUDIO_DISCOVER_21':
                sock.sendto(b'WIFI_AUDIO_HOST_21 ' + socket.gethostname().encode()[:40], addr)


def packets(sock):
    q = queue.Queue(32)
    with lock:
        peers[sock] = q
    try:
        while True:
            yield q.get(timeout=10)
    finally:
        with lock:
            peers.pop(sock, None)


class Native(socketserver.StreamRequestHandler):
    def handle(self):
        self.request.settimeout(6)
        try:
            size = self.rfile.read(1)[0]
            if size > 8 or self.rfile.read(size) != pin:
                self.wfile.write(b'\0')
                return
            if not self.rfile.read(1):
                return
            self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.wfile.write(struct.pack('>BQ', 1, time.time_ns() // 1000000))
            for timestamp, data in packets(self.request):
                self.wfile.write(struct.pack('>QI', timestamp, len(data)) + data)
        except (OSError, IndexError, queue.Empty):
            pass


def opus(sock):
    with subprocess.Popen(['ffmpeg', '-loglevel', 'error', '-f', 's16le', '-ar', '44100',
                           '-ac', '2', '-i', '-', '-c:a', 'libopus', '-b:a', '96k',
                           '-f', 'ogg', '-page_duration', '40000', '-flush_packets', '1', '-'],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        def feed():
            try:
                for _, data in packets(sock):
                    proc.stdin.write(data)
                    proc.stdin.flush()
            except (OSError, ValueError, queue.Empty):
                pass
            finally:
                proc.stdin.close()
        launch(feed)
        try:
            while chunk := proc.stdout.read1(4096):
                sock.sendall(chunk)
        finally:
            proc.kill()


class Browser(BaseHTTPRequestHandler):
    def do_GET(self):
        path = urlsplit(self.path).path
        if path == '/':
            path = '/index.html'
        static = {'/index.html': 'text/html; charset=utf-8', '/player.js': 'application/javascript',
                  '/sw.js': 'application/javascript', '/manifest.webmanifest': 'application/manifest+json',
                  '/192.png': 'image/png', '/512.png': 'image/png'}
        if path in static:
            data = (assets / path[1:]).read_bytes()
            self.send_response(200)
            self.send_header('Content-Type', static[path])
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        if path not in ('/stream', '/opus', '/access'):
            return self.send_error(404)
        if pin and self.headers.get('Authorization') != 'Basic ' + base64.b64encode(b'audio:' + pin).decode():
            self.send_response(401)
            self.send_header('WWW-Authenticate', 'Basic realm="Use audio and host PIN"')
            self.end_headers()
            return
        if path == '/access':
            self.send_response(303)
            self.send_header('Location', '/')
            self.end_headers()
            return
        compressed = path == '/opus'
        if compressed and not encoders.acquire(False):
            return self.send_error(503)
        try:
            self.connection.settimeout(6)
            self.send_response(200)
            self.send_header('Content-Type', 'audio/ogg; codecs=opus' if compressed else 'audio/wav')
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            if compressed:
                return opus(self.connection)
            self.wfile.write(struct.pack('<4sI4s4sIHHIIHH4sI', b'RIFF', 2147483639, b'WAVE',
                                         b'fmt ', 16, 1, 2, 44100, 176400, 4, 16, b'data', 2147483603))
            for _, data in packets(self.connection):
                self.wfile.write(data)
        except (OSError, queue.Empty):
            pass
        finally:
            if compressed:
                encoders.release()


def main():
    global pin
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pin', action='store_true', help='Prompt for a session PIN')
    parser.add_argument('--bind', default='0.0.0.0')
    parser.add_argument('--format', choices=['pulse', 'dshow', 'avfoundation', 'lavfi'], required=True)
    parser.add_argument('--device', required=True)
    args = parser.parse_args()
    if args.pin:
        if sys.stdin.isatty():
            pin = getpass.getpass('Session PIN: ').encode()
        else:
            pin = sys.stdin.readline().strip().encode()
        if not (pin.isdigit() and 4 <= len(pin) <= 8):
            parser.error('Use 4–8 digits')
    cmd = ['ffmpeg', '-nostdin', '-loglevel', 'error']
    if args.format == 'lavfi':
        cmd.append('-re')
    cmd += ['-f', args.format, '-i', args.device, '-f', 's16le', '-ac', '2', '-ar', '44100', '-']
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.bind((args.bind, 50007))
    launch(discover, udp)
    socketserver.ThreadingTCPServer.daemon_threads = True
    socketserver.ThreadingTCPServer.allow_reuse_address = True
    with socketserver.ThreadingTCPServer((args.bind, 50006), Native) as native, \
            ThreadingHTTPServer((args.bind, 8080), Browser) as web, \
            subprocess.Popen(cmd, stdout=subprocess.PIPE) as capture:
        launch(native.serve_forever)
        launch(web.serve_forever)
        print('Listening on TCP 50006 and HTTP 8080. Trusted LAN only. Ctrl+C stops capture.', flush=True)
        try:
            while data := capture.stdout.read(1024):
                packet = time.time_ns() // 1000000, data
                with lock:
                    for q in peers.values():
                        try:
                            q.put_nowait(packet)
                        except queue.Full:
                            pass
        except KeyboardInterrupt:
            pass
        finally:
            capture.terminate()


if __name__ == '__main__':
    main()
