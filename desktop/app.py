"""
WiFi Audio Streamer - Cross-Platform Desktop App (Windows / Ubuntu / macOS)
Monochrome UI matching Android APK v2.2.1. Zero emojis.
Features:
  - Host Mode: Broadcast system audio to Android APKs (TCP 50006), UDP 50007 Nearby, Web (:8080)
  - Listener Mode: Auto UDP 50008 low-latency receiver + TCP 50006 fallback + Bounded WASAPI buffer
  - Mic Bridge Receiver (UDP 50009): Routes Phone Bluetooth headset mic to PC Virtual Mic (Google Meet / Calls)
  - Auto PIN Prompt Dialog on Host & Listener
"""

import base64
import collections
import http.server
import platform
import queue
import shutil
import socket
import socketserver
import struct
import subprocess
import sys
import threading
import time
import tkinter as tk
from pathlib import Path
from tkinter import messagebox, ttk
from urllib.parse import urlsplit

try:
    import numpy as np
    HAS_NUMPY = True
except ImportError:
    HAS_NUMPY = False

try:
    import soundcard as sc
    HAS_SOUNDCARD = True
except Exception:
    HAS_SOUNDCARD = False

try:
    import qrcode
    HAS_QR = True
except ImportError:
    HAS_QR = False

OS_NAME = platform.system()  # "Windows", "Linux", "Darwin"
SAMPLE_RATE = 44100
CHANNELS = 2
CHUNK_FRAMES = 256           # ~5.8ms per 1024-byte packet (matches Android CHUNK_SIZE=1024)
CHUNK_BYTES = CHUNK_FRAMES * CHANNELS * 2

DISCOVER_PORT = 50007
NATIVE_PORT = 50006
UDP_AUDIO_PORT = 50008
UDP_MIC_PORT = 50009
HTTP_PORT = 8080
DISCOVER_QUERY = b"WIFI_AUDIO_DISCOVER_21"
DISCOVER_REPLY = b"WIFI_AUDIO_HOST_21 "

# Monochrome Palette
BG_DARK = "#0D0D0D"
SURFACE = "#171717"
CARD_BG = "#212121"
CARD_HOVER = "#2B2B2B"
BORDER = "#333333"
TEXT_PRIMARY = "#ECECEC"
TEXT_SECONDARY = "#9B9B9B"
WHITE = "#FFFFFF"
WHITE_HOVER = "#E5E5E5"
BLACK = "#0D0D0D"
ACCENT_GREEN = "#10A37F"
ACCENT_RED = "#EF4444"
ACCENT_RED_HOVER = "#DC2626"

FONT_FAMILY = "Segoe UI" if OS_NAME == "Windows" else ("SF Pro Text" if OS_NAME == "Darwin" else "Ubuntu")
MONO_FAMILY = "Consolas" if OS_NAME == "Windows" else "monospace"


def find_assets_dir():
    candidates = []
    if getattr(sys, "_MEIPASS", None):
        candidates.append(Path(sys._MEIPASS) / "assets")
    here = Path(__file__).resolve().parent
    candidates.append(here.parent / "app" / "src" / "main" / "assets")
    candidates.append(here / "assets")
    for p in candidates:
        if (p / "index.html").exists():
            return p
    return None


def get_local_ips():
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        primary = s.getsockname()[0]
        s.close()
        if primary and not primary.startswith("127."):
            ips.append(primary)
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips or ["127.0.0.1"]


def create_wav_header(sample_rate=SAMPLE_RATE, channels=CHANNELS, bits=16):
    data_len = 2147483603
    byte_rate = sample_rate * channels * (bits // 8)
    align = channels * (bits // 8)
    return struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF", data_len + 36, b"WAVE", b"fmt ", 16,
        1, channels, sample_rate, byte_rate, align, bits,
        b"data", data_len,
    )


def _is_virtual_sink_name(name):
    low = name.lower()
    return any(k in low for k in ("virtual", "cable", "voicemeeter", "blackhole", "soundflower", "wifiaudio_mic"))


def enumerate_audio_sources():
    """Return physical playback/loopback sources first (avoids echoing virtual mic back)."""
    physical = []
    virtual = []
    inputs = []

    if HAS_SOUNDCARD:
        try:
            def_spk = sc.default_speaker()
            all_spks = sc.all_speakers()
            seen = set()
            ordered = ([def_spk] if def_spk else []) + [s for s in all_spks if not def_spk or s.id != def_spk.id]
            for spk in ordered:
                if spk.id in seen:
                    continue
                seen.add(spk.id)
                entry = (f"Speaker Loopback: {spk.name}", "sc_loopback", spk.name)
                if _is_virtual_sink_name(spk.name):
                    virtual.append(entry)
                else:
                    physical.append(entry)
        except Exception:
            pass
        try:
            for mic in sc.all_microphones(include_loopback=(OS_NAME == "Windows")):
                inputs.append((f"Input: {mic.name}", "sc_mic", mic.id))
        except Exception:
            pass

    if shutil.which("ffmpeg"):
        if OS_NAME == "Linux" and shutil.which("pactl"):
            try:
                out = subprocess.check_output(["pactl", "list", "short", "sources"], text=True, timeout=3)
                for line in out.splitlines():
                    parts = line.split("\t")
                    if len(parts) >= 2:
                        name = parts[1].strip()
                        physical.append((f"Pulse/PipeWire: {name}", "ffmpeg_pulse", name))
            except Exception:
                pass
        elif OS_NAME == "Darwin":
            try:
                proc = subprocess.run(
                    ["ffmpeg", "-f", "avfoundation", "-list_devices", "true", "-i", ""],
                    capture_output=True, text=True, timeout=4
                )
                in_audio = False
                for line in proc.stderr.splitlines():
                    if "AVFoundation audio devices" in line:
                        in_audio = True
                        continue
                    if in_audio and "] [" in line:
                        bracket = line.split("] [")[-1]
                        idx, _, dev = bracket.partition("]")
                        physical.append((f"macOS [{idx.strip()}]: {dev.strip()}", "ffmpeg_avf", f":{idx.strip()}"))
            except Exception:
                pass

    sources = physical + inputs + virtual
    if not sources:
        sources.append(("Default Audio Device", "auto", ""))
    return sources


def enumerate_virtual_mic_sinks():
    """Return speaker sinks suitable for feeding virtual microphones (Meet / Zoom / Discord)."""
    sinks = ["Disabled"]
    if HAS_SOUNDCARD:
        try:
            virt = []
            other = []
            for s in sc.all_speakers():
                if _is_virtual_sink_name(s.name):
                    virt.append(s.name)
                else:
                    other.append(s.name)
            sinks.extend(virt)
        except Exception:
            pass
    return sinks


def pick_default_virtual_sink(sinks):
    for s in sinks:
        low = s.lower()
        if "virtual speakers" in low or "cable input" in low or "voicemeeter input" in low or "blackhole" in low:
            return s
    for s in sinks:
        if s != "Disabled":
            return s
    return "Disabled"


def scan_nearby_hosts(timeout=2.0):
    found = {}
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.settimeout(0.35)
        targets = {"255.255.255.255"}
        for ip in get_local_ips():
            parts = ip.split(".")
            if len(parts) == 4:
                targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.255")

        for _ in range(3):
            for t in targets:
                try:
                    sock.sendto(DISCOVER_QUERY, (t, DISCOVER_PORT))
                except Exception:
                    pass
            end = time.monotonic() + (timeout / 3.0)
            while time.monotonic() < end:
                try:
                    data, addr = sock.recvfrom(256)
                    if data.startswith(DISCOVER_REPLY):
                        name = data[len(DISCOVER_REPLY):].decode("utf-8", errors="ignore").strip() or addr[0]
                        found[addr[0]] = name
                except socket.timeout:
                    break
                except Exception:
                    break
    finally:
        sock.close()
    return found


class DesktopHostEngine:
    """Broadcasts 44.1 kHz Stereo PCM over TCP 50006, UDP 50007 Discovery, HTTP 8080,
    and receives Phone BT Mic (UDP 50009) into a Virtual Mic Sink."""

    def __init__(self, source_kind, source_id, pin="", mic_sink_name="Disabled",
                 log_cb=None, level_cb=None, clients_cb=None, mic_status_cb=None):
        self.source_kind = source_kind
        self.source_id = source_id
        self.pin_str = pin.strip()
        self.pin = self.pin_str.encode("utf-8")
        self.mic_sink_name = mic_sink_name
        self.log_cb = log_cb or (lambda m: None)
        self.level_cb = level_cb or (lambda v: None)
        self.clients_cb = clients_cb or (lambda c: None)
        self.mic_status_cb = mic_status_cb or (lambda m: None)

        self.running = False
        self.peers = {}
        self.lock = threading.Lock()
        self.assets_dir = find_assets_dir()

        self.udp_sock = None
        self.mic_sock = None
        self.native_srv = None
        self.web_srv = None
        self.capture_proc = None
        self.mic_queue = collections.deque(maxlen=6)
        self.mic_lock = threading.Lock()

    def start(self):
        self.running = True
        threading.Thread(target=self._run_discovery, daemon=True).start()
        threading.Thread(target=self._run_native_server, daemon=True).start()
        threading.Thread(target=self._run_web_server, daemon=True).start()
        threading.Thread(target=self._run_mic_bridge_receiver, daemon=True).start()
        threading.Thread(target=self._run_capture, daemon=True).start()

    def stop(self):
        self.running = False
        for sock in (self.udp_sock, self.mic_sock):
            if sock:
                try:
                    sock.close()
                except Exception:
                    pass
        for srv in (self.native_srv, self.web_srv):
            if srv:
                try:
                    srv.shutdown()
                    srv.server_close()
                except Exception:
                    pass
        if self.capture_proc:
            try:
                self.capture_proc.terminate()
            except Exception:
                pass
        with self.lock:
            self.peers.clear()
        with self.mic_lock:
            self.mic_queue.clear()
        self.clients_cb(0)
        self.level_cb(0.0)
        self.mic_status_cb("Mic Bridge: Idle")

    def _broadcast_chunk(self, pcm_bytes):
        ts = time.time_ns() // 1000000
        pkt = (ts, pcm_bytes)
        with self.lock:
            for q in list(self.peers.values()):
                if q.full():
                    try:
                        q.get_nowait()
                    except queue.Empty:
                        pass
                try:
                    q.put_nowait(pkt)
                except queue.Full:
                    pass

    def _run_discovery(self):
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", DISCOVER_PORT))
            sock.settimeout(0.5)
            self.udp_sock = sock
            hostname = socket.gethostname().encode("utf-8", errors="ignore")[:40]
            while self.running:
                try:
                    data, addr = sock.recvfrom(128)
                    if data == DISCOVER_QUERY:
                        sock.sendto(DISCOVER_REPLY + hostname, addr)
                except socket.timeout:
                    continue
                except Exception:
                    break
        except Exception as e:
            self.log_cb(f"Discovery port {DISCOVER_PORT} unavailable: {e}")

    def _run_mic_bridge_receiver(self):
        """Receives 16 kHz mono PCM from mobile Bluetooth headset (UDP 50009),
        upsamples to 44.1 kHz stereo, and feeds selected Virtual Mic sink."""
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", UDP_MIC_PORT))
            sock.settimeout(0.5)
            self.mic_sock = sock
        except Exception as e:
            self.log_cb(f"Mic Bridge UDP {UDP_MIC_PORT} unavailable: {e}")
            return

        if not HAS_SOUNDCARD or not HAS_NUMPY:
            return

        sink_name = self.mic_sink_name
        if not sink_name or sink_name == "Disabled":
            self.mic_status_cb("Mic Bridge: No virtual sink selected (see Settings)")
            return

        def play_worker():
            try:
                spk = sc.get_speaker(sink_name)
                with spk.player(samplerate=SAMPLE_RATE, channels=CHANNELS, blocksize=1764) as player:
                    while self.running:
                        chunk = None
                        with self.mic_lock:
                            if len(self.mic_queue) >= 2:
                                chunk = np.concatenate([self.mic_queue.popleft(), self.mic_queue.popleft()], axis=0)
                            elif len(self.mic_queue) == 1:
                                chunk = self.mic_queue.popleft()
                        if chunk is not None:
                            player.play(chunk)
                        else:
                            time.sleep(0.004)
            except Exception as e:
                self.log_cb(f"Virtual Mic output error ({sink_name}): {e}")

        threading.Thread(target=play_worker, daemon=True).start()
        self.mic_status_cb(f"Mic Bridge ready (UDP {UDP_MIC_PORT} -> {sink_name[:28]})")

        last_client = None
        last_seq = -1
        while self.running:
            try:
                data, addr = sock.recvfrom(2048)
            except socket.timeout:
                continue
            except Exception:
                break

            if data.startswith(b"JOIN:") or data.startswith(b"PING:"):
                req_pin = data.split(b":", 1)[1].decode("utf-8", errors="ignore").strip()
                if req_pin == self.pin_str:
                    if data.startswith(b"JOIN:"):
                        sock.sendto(b"OK_MIC", addr)
                    if last_client != addr[0]:
                        last_client = addr[0]
                        self.log_cb(f"BT Mic connected from {addr[0]} -> {sink_name}")
                        self.mic_status_cb(f"Mic LIVE from {addr[0]}")
                elif data.startswith(b"JOIN:"):
                    sock.sendto(b"ERR_PIN", addr)
                continue

            if data == b"BYE":
                last_client = None
                self.mic_status_cb(f"Mic Bridge ready ({sink_name[:28]})")
                continue

            if len(data) <= 2:
                continue

            seq = struct.unpack(">H", data[:2])[0]
            diff = (seq - last_seq) & 0xFFFF
            if last_seq != -1 and not (1 <= diff <= 500 or diff > 60000):
                if not (500 < diff < 32000):
                    continue
            last_seq = seq

            pcm = np.frombuffer(data[2:], dtype=np.int16).astype(np.float32) / 32768.0
            if len(pcm) < 16:
                continue

            # Linear resample 16 kHz -> 44.1 kHz cleanly
            out_len = int(round(len(pcm) * SAMPLE_RATE / 16000.0))
            x_old = np.linspace(0.0, 1.0, len(pcm), endpoint=False)
            x_new = np.linspace(0.0, 1.0, out_len, endpoint=False)
            up = np.interp(x_new, x_old, pcm).astype(np.float32)
            stereo = np.column_stack((up, up))
            with self.mic_lock:
                self.mic_queue.append(stereo)

    def _packets_for(self, sock):
        q = queue.Queue(32)
        with self.lock:
            self.peers[sock] = q
            cnt = len(self.peers)
        self.clients_cb(cnt)
        try:
            while self.running:
                try:
                    yield q.get(timeout=2.0)
                except queue.Empty:
                    if not self.running:
                        break
        finally:
            with self.lock:
                self.peers.pop(sock, None)
                cnt = len(self.peers)
            self.clients_cb(cnt)

    def _run_native_server(self):
        engine = self

        class NativeHandler(socketserver.StreamRequestHandler):
            def handle(self):
                self.request.settimeout(6)
                try:
                    size = self.rfile.read(1)[0]
                    if size > 8 or self.rfile.read(size) != engine.pin:
                        self.wfile.write(b"\0")
                        return
                    if not self.rfile.read(1):
                        return
                    self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    self.request.settimeout(None)
                    self.wfile.write(struct.pack(">BQ", 1, time.time_ns() // 1000000))
                    self.wfile.flush()
                    engine.log_cb(f"APK listener connected: {self.client_address[0]}")
                    for ts, data in engine._packets_for(self.request):
                        self.wfile.write(struct.pack(">QI", ts, len(data)) + data)
                        self.wfile.flush()
                except Exception:
                    pass

        try:
            socketserver.ThreadingTCPServer.allow_reuse_address = True
            socketserver.ThreadingTCPServer.daemon_threads = True
            self.native_srv = socketserver.ThreadingTCPServer(("0.0.0.0", NATIVE_PORT), NativeHandler)
            self.log_cb(f"Native server listening on TCP {NATIVE_PORT}")
            self.native_srv.serve_forever()
        except Exception as e:
            if self.running:
                self.log_cb(f"TCP {NATIVE_PORT} error: {e}")

    def _run_web_server(self):
        engine = self
        wav_hdr = create_wav_header()

        class WebHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def do_GET(self):
                path = urlsplit(self.path).path
                if path == "/":
                    path = "/index.html"
                static_types = {
                    "/index.html": "text/html; charset=utf-8",
                    "/player.js": "application/javascript",
                    "/sw.js": "application/javascript",
                    "/manifest.webmanifest": "application/manifest+json",
                    "/192.png": "image/png",
                    "/512.png": "image/png",
                }
                if path in static_types and engine.assets_dir and (engine.assets_dir / path[1:]).exists():
                    data = (engine.assets_dir / path[1:]).read_bytes()
                    self.send_response(200)
                    self.send_header("Content-Type", static_types[path])
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return

                if path not in ("/stream", "/opus", "/access"):
                    self.send_error(404)
                    return

                if engine.pin:
                    expected = "Basic " + base64.b64encode(b"audio:" + engine.pin).decode()
                    if self.headers.get("Authorization") != expected:
                        self.send_response(401)
                        self.send_header("WWW-Authenticate", 'Basic realm="Use audio and host PIN"')
                        self.end_headers()
                        return

                if path == "/access":
                    self.send_response(303)
                    self.send_header("Location", "/")
                    self.end_headers()
                    return

                try:
                    self.connection.settimeout(6)
                    self.send_response(200)
                    self.send_header("Content-Type", "audio/wav")
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    self.wfile.write(wav_hdr)
                    self.wfile.flush()
                    engine.log_cb(f"Browser listener connected: {self.client_address[0]}")
                    for _, data in engine._packets_for(self.connection):
                        self.wfile.write(data)
                        self.wfile.flush()
                except Exception:
                    pass

        try:
            self.web_srv = http.server.ThreadingHTTPServer(("0.0.0.0", HTTP_PORT), WebHandler)
            self.log_cb(f"Web receiver ready at http://{get_local_ips()[0]}:{HTTP_PORT}")
            self.web_srv.serve_forever()
        except Exception as e:
            if self.running:
                self.log_cb(f"Web port {HTTP_PORT} error: {e}")

    def _run_capture(self):
        if self.source_kind in ("sc_loopback", "sc_mic") and HAS_SOUNDCARD and HAS_NUMPY:
            try:
                if self.source_kind == "sc_loopback":
                    mic = sc.get_microphone(id=str(self.source_id), include_loopback=True)
                else:
                    mic = sc.get_microphone(id=str(self.source_id), include_loopback=(OS_NAME == "Windows"))
                self.log_cb(f"Streaming audio from: {mic.name}")
                last_lvl = 0.0
                with mic.recorder(samplerate=SAMPLE_RATE, channels=CHANNELS, blocksize=1024) as rec:
                    while self.running:
                        frames = rec.record(numframes=CHUNK_FRAMES)
                        clipped = np.clip(frames * 0.92, -1.0, 1.0)
                        pcm = (clipped * 32767.0).astype(np.int16).tobytes()
                        self._broadcast_chunk(pcm)
                        now = time.monotonic()
                        if now - last_lvl > 0.08:
                            last_lvl = now
                            self.level_cb(float(np.max(np.abs(frames))) if len(frames) else 0.0)
                return
            except Exception as e:
                self.log_cb(f"Native capture fallback triggered: {e}")

        if not shutil.which("ffmpeg"):
            self.log_cb("Error: Neither native loopback nor ffmpeg is available.")
            self.stop()
            return

        fmt = "pulse" if self.source_kind == "ffmpeg_pulse" else ("avfoundation" if self.source_kind == "ffmpeg_avf" else "lavfi")
        dev = self.source_id or "anullsrc"
        cmd = ["ffmpeg", "-nostdin", "-loglevel", "error", "-f", fmt, "-i", dev,
               "-f", "s16le", "-ac", str(CHANNELS), "-ar", str(SAMPLE_RATE), "-"]
        self.log_cb(f"Streaming via FFmpeg ({fmt}: {dev})")
        try:
            self.capture_proc = subprocess.Popen(cmd, stdout=subprocess.PIPE)
            last_lvl = 0.0
            while self.running:
                data = self.capture_proc.stdout.read(CHUNK_BYTES)
                if not data:
                    break
                self._broadcast_chunk(data)
                if HAS_NUMPY and time.monotonic() - last_lvl > 0.08:
                    last_lvl = time.monotonic()
                    arr = np.frombuffer(data, dtype=np.int16)
                    self.level_cb(float(np.max(np.abs(arr)) / 32768.0) if len(arr) else 0.0)
        except Exception as e:
            self.log_cb(f"FFmpeg capture error: {e}")


class AdaptiveJitterBuffer:
    """Sequence-reordered adaptive jitter buffer with smooth Packet Loss Concealment (PLC).

    Absorbs Android Wi-Fi power-save bursts without mid-stream overwrites, reorders
    out-of-sequence 16-bit UDP packets, dynamically widens/tightens target buffering
    (35-105ms), and emits smooth exponential fade-out + resume crossfade instead of
    hard silence cuts when network packets drop or stall.
    """

    def __init__(
        self,
        sample_rate=SAMPLE_RATE,
        channels=CHANNELS,
        initial_target_frames=2048,
        min_target_frames=1536,
        max_target_frames=4608,
        max_cap_frames=7168,
    ):
        self.sample_rate = sample_rate
        self.channels = channels
        self.target_frames = initial_target_frames
        self.min_target_frames = min_target_frames
        self.max_target_frames = max_target_frames
        self.max_cap_frames = max_cap_frames
        self._lock = threading.Lock()
        self._slots = {}
        self._head_u_seq = None
        self._tcp_seq = 0
        self._partial = None
        self._buffered_frames = 0
        self._prefilling = True
        self._in_plc = False
        self._last_tail = np.zeros((CHUNK_FRAMES, channels), dtype=np.float32)
        self._avg_pkt_frames = CHUNK_FRAMES
        self._clean_pulls = 0
        self.underruns = 0
        self.late_drops = 0
        self.overflow_drops = 0
        self.lost_packets = 0

    @staticmethod
    def _seq_diff(a, b):
        d = (a - b) & 0xFFFF
        return d - 0x10000 if d >= 0x8000 else d

    @staticmethod
    def decode_pcm16(pcm_bytes, channels=CHANNELS):
        if not pcm_bytes:
            return None
        arr = np.frombuffer(pcm_bytes, dtype=np.int16).astype(np.float32) / 32768.0
        usable = (len(arr) // channels) * channels
        if usable <= 0:
            return None
        return arr[:usable].reshape(-1, channels)

    def clear(self):
        with self._lock:
            self._slots.clear()
            self._head_u_seq = None
            self._tcp_seq = 0
            self._partial = None
            self._buffered_frames = 0
            self._prefilling = True
            self._in_plc = False
            self._last_tail = np.zeros((CHUNK_FRAMES, self.channels), dtype=np.float32)
            self._clean_pulls = 0

    def is_ready(self):
        with self._lock:
            return (not self._prefilling) or self._buffered_frames >= self.target_frames

    def _trim_overflow_locked(self):
        limit = max(self.max_cap_frames, self.target_frames + 2048)
        while self._buffered_frames > limit:
            if self._partial is not None:
                self._buffered_frames -= len(self._partial)
                self._partial = None
                self.overflow_drops += 1
            elif self._slots:
                oldest = min(self._slots)
                dropped = self._slots.pop(oldest)
                self._buffered_frames -= len(dropped)
                self._head_u_seq = oldest + 1
                self.overflow_drops += 1
            else:
                break

    def push_udp(self, seq, pcm_bytes):
        arr = self.decode_pcm16(pcm_bytes, self.channels)
        if arr is None:
            return
        with self._lock:
            self._avg_pkt_frames = len(arr)
            if self._head_u_seq is None:
                self._head_u_seq = seq
                u_seq = seq
            else:
                delta = self._seq_diff(seq, self._head_u_seq & 0xFFFF)
                if -500 <= delta < 0:
                    self.late_drops += 1
                    return
                if delta > 500 or delta < -500:
                    self._slots.clear()
                    self._partial = None
                    self._buffered_frames = 0
                    self._head_u_seq = seq
                    self._prefilling = True
                    u_seq = seq
                else:
                    u_seq = self._head_u_seq + delta
            if u_seq in self._slots:
                return
            self._slots[u_seq] = arr
            self._buffered_frames += len(arr)
            self._trim_overflow_locked()

    def push_tcp(self, pcm_bytes):
        arr = self.decode_pcm16(pcm_bytes, self.channels)
        if arr is None:
            return
        with self._lock:
            self._avg_pkt_frames = len(arr)
            if self._head_u_seq is None:
                self._head_u_seq = 0
                self._tcp_seq = 0
            u_seq = self._tcp_seq
            self._tcp_seq += 1
            self._slots[u_seq] = arr
            self._buffered_frames += len(arr)
            self._trim_overflow_locked()

    def pull_block(self, n_frames=512):
        with self._lock:
            if self._prefilling:
                if self._buffered_frames < self.target_frames:
                    self._in_plc = True
                    return np.zeros((n_frames, self.channels), dtype=np.float32), False
                self._prefilling = False

            parts = []
            needed = n_frames
            had_real = False
            underran = False

            while needed > 0:
                if self._partial is not None:
                    chunk = self._partial
                    self._partial = None
                    self._buffered_frames -= len(chunk)
                    is_real = True
                elif self._slots and self._head_u_seq is not None:
                    if self._head_u_seq in self._slots:
                        chunk = self._slots.pop(self._head_u_seq)
                        self._buffered_frames -= len(chunk)
                        self._head_u_seq += 1
                        is_real = True
                    else:
                        earliest = min(self._slots)
                        if earliest > self._head_u_seq:
                            gap = earliest - self._head_u_seq
                            if gap <= 2:
                                self._head_u_seq += 1
                                self.lost_packets += 1
                                plc_len = min(needed, self._avg_pkt_frames, len(self._last_tail))
                                fade = np.linspace(0.6, 0.0, plc_len, dtype=np.float32)[:, None]
                                chunk = self._last_tail[-plc_len:] * fade
                                self._last_tail = np.zeros_like(self._last_tail)
                                is_real = False
                                self._in_plc = True
                            else:
                                self.lost_packets += gap
                                self._head_u_seq = earliest
                                chunk = self._slots.pop(earliest)
                                self._buffered_frames -= len(chunk)
                                self._head_u_seq += 1
                                is_real = True
                                self._in_plc = True
                        else:
                            self._head_u_seq = earliest
                            chunk = self._slots.pop(earliest)
                            self._buffered_frames -= len(chunk)
                            self._head_u_seq += 1
                            is_real = True
                else:
                    underran = True
                    plc_len = min(needed, len(self._last_tail))
                    if plc_len > 0 and np.any(self._last_tail):
                        fade = np.linspace(0.55, 0.0, plc_len, dtype=np.float32)[:, None]
                        parts.append(self._last_tail[-plc_len:] * fade)
                        needed -= plc_len
                    if needed > 0:
                        parts.append(np.zeros((needed, self.channels), dtype=np.float32))
                        needed = 0
                    self._last_tail = np.zeros((CHUNK_FRAMES, self.channels), dtype=np.float32)
                    break

                if len(chunk) > needed:
                    take = chunk[:needed]
                    rem = chunk[needed:]
                    self._partial = rem
                    self._buffered_frames += len(rem)
                else:
                    take = chunk

                if is_real:
                    had_real = True
                    if self._in_plc and len(take) > 0:
                        ramp_n = min(128, len(take))
                        ramp = np.linspace(0.0, 1.0, ramp_n, dtype=np.float32)[:, None]
                        take = take.copy()
                        take[:ramp_n] *= ramp
                        self._in_plc = False
                    if len(take) >= len(self._last_tail):
                        self._last_tail = take[-len(self._last_tail):].copy()
                    elif len(take) > 0:
                        shift = len(take)
                        self._last_tail = np.concatenate((self._last_tail[shift:], take), axis=0)

                parts.append(take)
                needed -= len(take)

            out = parts[0] if len(parts) == 1 else np.concatenate(parts, axis=0)
            if underran:
                self.underruns += 1
                self._clean_pulls = 0
                self.target_frames = min(self.max_target_frames, self.target_frames + 512)
                self._prefilling = True
                self._in_plc = True
            elif had_real:
                self._clean_pulls += 1
                if self._clean_pulls >= 300 and self.target_frames > self.min_target_frames:
                    self._clean_pulls = 0
                    self.target_frames = max(self.min_target_frames, self.target_frames - 256)
            return out, had_real

    def stats(self):
        with self._lock:
            return {
                "buffered_ms": round(self._buffered_frames * 1000.0 / self.sample_rate, 1),
                "target_ms": round(self.target_frames * 1000.0 / self.sample_rate, 1),
                "underruns": self.underruns,
                "lost": self.lost_packets,
                "late": self.late_drops,
                "overflow": self.overflow_drops,
            }


class DesktopListenerEngine:
    """Connects via low-latency UDP (50008) with automatic TCP (50006) fallback,
    adaptive jitter buffer + WASAPI playback thread, and auto PIN prompt trigger."""

    def __init__(self, host_ip, pin="", log_cb=None, level_cb=None, on_stop=None, on_pin_required=None):
        self.host_ip = host_ip.strip()
        self.pin_str = pin.strip()
        self.pin = self.pin_str.encode("utf-8")
        self.log_cb = log_cb or (lambda m: None)
        self.level_cb = level_cb or (lambda v: None)
        self.on_stop = on_stop or (lambda: None)
        self.on_pin_required = on_pin_required or (lambda ip: None)
        self.volume = 0.85
        self.running = False
        self.sock = None
        self.udp_sock = None
        self.jitter_buffer = AdaptiveJitterBuffer() if HAS_NUMPY else None

    def start(self):
        self.running = True
        if self.jitter_buffer is not None:
            self.jitter_buffer.clear()
        threading.Thread(target=self._run, daemon=True).start()

    def stop(self):
        self.running = False
        if self.udp_sock:
            try:
                self.udp_sock.sendto(b"BYE", (self.host_ip, UDP_AUDIO_PORT))
            except Exception:
                pass
            try:
                self.udp_sock.close()
            except Exception:
                pass
        if self.sock:
            try:
                self.sock.close()
            except Exception:
                pass
        if self.jitter_buffer is not None:
            self.jitter_buffer.clear()
        self.level_cb(0.0)

    def _enqueue_pcm(self, pcm_bytes):
        if self.jitter_buffer is not None:
            self.jitter_buffer.push_tcp(pcm_bytes)

    def _playback_loop(self, spk):
        if self.jitter_buffer is None:
            return
        wait_until = time.monotonic() + 0.5
        while self.running and time.monotonic() < wait_until:
            if self.jitter_buffer.is_ready():
                break
            time.sleep(0.002)

        last_lvl = 0.0
        last_stat = time.monotonic()
        try:
            with spk.player(samplerate=SAMPLE_RATE, channels=CHANNELS, blocksize=2048) as player:
                while self.running:
                    out, active = self.jitter_buffer.pull_block(512)
                    out = np.clip(out * self.volume, -1.0, 1.0)
                    player.play(out)
                    now = time.monotonic()
                    if now - last_lvl > 0.08:
                        last_lvl = now
                        self.level_cb(float(np.max(np.abs(out))) if active and len(out) else 0.0)
                    if now - last_stat > 8.0:
                        last_stat = now
                        st = self.jitter_buffer.stats()
                        if st["underruns"] or st["lost"] or st["overflow"]:
                            self.log_cb(
                                f"Jitter buffer: target={st['target_ms']}ms | "
                                f"buf={st['buffered_ms']}ms | "
                                f"underruns={st['underruns']} lost={st['lost']}"
                            )
        except Exception as e:
            if self.running:
                self.log_cb(f"Audio output error: {e}")

    def _try_udp(self, spk):
        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        udp.settimeout(0.7)
        try:
            udp.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 131072)
        except Exception:
            pass
        try:
            udp.sendto(f"JOIN:{self.pin_str}".encode("utf-8"), (self.host_ip, UDP_AUDIO_PORT))
            data, _ = udp.recvfrom(2048)
        except Exception:
            udp.close()
            return False

        if data.startswith(b"ERR_PIN"):
            udp.close()
            self.log_cb("Host requires a PIN.")
            self.on_pin_required(self.host_ip)
            return "PIN_ERROR"
        if not (data.startswith(b"OK:") or len(data) > 10):
            udp.close()
            return False

        self.udp_sock = udp
        udp.settimeout(1.5)
        self.log_cb(f"Connected via UDP to {self.host_ip}:{UDP_AUDIO_PORT} (Adaptive Jitter Buffer | {spk.name})")

        threading.Thread(target=self._playback_loop, args=(spk,), daemon=True).start()

        def ping_loop():
            ping_msg = f"PING:{self.pin_str}".encode("utf-8")
            while self.running and self.udp_sock is udp:
                try:
                    udp.sendto(ping_msg, (self.host_ip, UDP_AUDIO_PORT))
                except Exception:
                    break
                time.sleep(1.2)

        threading.Thread(target=ping_loop, daemon=True).start()

        if len(data) > 10 and not data.startswith(b"OK:") and self.jitter_buffer is not None:
            seq = struct.unpack(">H", data[:2])[0]
            self.jitter_buffer.push_udp(seq, data[10:])

        timeouts = 0
        while self.running:
            try:
                pkt, _ = udp.recvfrom(4096)
                timeouts = 0
                if len(pkt) <= 10 or self.jitter_buffer is None:
                    continue
                seq = struct.unpack(">H", pkt[:2])[0]
                self.jitter_buffer.push_udp(seq, pkt[10:])
            except socket.timeout:
                timeouts += 1
                if timeouts >= 4:
                    self.log_cb("UDP stream timed out.")
                    break
            except Exception:
                break
        return True

    def _run(self):
        if not HAS_SOUNDCARD or not HAS_NUMPY:
            self.log_cb("Error: soundcard and numpy are required.")
            self.running = False
            self.on_stop()
            return

        try:
            spk = sc.default_speaker()
            udp_res = self._try_udp(spk)
            if udp_res == "PIN_ERROR" or udp_res is True:
                return

            sock = socket.create_connection((self.host_ip, NATIVE_PORT), timeout=4)
            self.sock = sock
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            try:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8192)
            except Exception:
                pass
            sock.sendall(bytes([len(self.pin)]) + self.pin + b"\x00")
            accepted = sock.recv(1)
            if not accepted or accepted[0] == 0:
                self.log_cb("Host requires a PIN.")
                self.on_pin_required(self.host_ip)
                return
            sock.recv(8)
            sock.settimeout(5)
            self.log_cb(f"Connected via TCP to {self.host_ip}:{NATIVE_PORT} (Output: {spk.name})")

            threading.Thread(target=self._playback_loop, args=(spk,), daemon=True).start()

            def read_exact(n):
                buf = bytearray()
                while len(buf) < n and self.running:
                    chunk = sock.recv(n - len(buf))
                    if not chunk:
                        raise EOFError("Stream closed by host")
                    buf.extend(chunk)
                return bytes(buf)

            while self.running:
                hdr = read_exact(12)
                _, size = struct.unpack(">QI", hdr)
                if size <= 0 or size > 32768:
                    break
                pcm = read_exact(size)
                self._enqueue_pcm(pcm)
        except Exception as e:
            if self.running:
                self.log_cb(f"Disconnected: {e}")
        finally:
            self.stop()
            self.on_stop()


class PillButton(tk.Canvas):
    """Custom smooth rounded pill button matching Android monochrome UI."""

    def __init__(self, master, text, command=None, bg_fill=WHITE, fg_text=BLACK,
                 hover_fill=WHITE_HOVER, border_color="", radius=22, height=46,
                 font_spec=None, parent_bg=BG_DARK, **kwargs):
        super().__init__(master, height=height, bg=parent_bg, highlightthickness=0, cursor="hand2", **kwargs)
        self._text = text
        self._command = command
        self._bg_fill = bg_fill
        self._fg_text = fg_text
        self._hover_fill = hover_fill
        self._border_color = border_color
        self._radius = radius
        self._font = font_spec or (FONT_FAMILY, 10, "bold")
        self._disabled = False
        self._hovered = False

        self.bind("<Configure>", lambda e: self._redraw())
        self.bind("<Enter>", self._on_enter)
        self.bind("<Leave>", self._on_leave)
        self.bind("<Button-1>", self._on_click)

    def set_style(self, text=None, bg_fill=None, fg_text=None, hover_fill=None, border_color=None, disabled=None):
        if text is not None:
            self._text = text
        if bg_fill is not None:
            self._bg_fill = bg_fill
        if fg_text is not None:
            self._fg_text = fg_text
        if hover_fill is not None:
            self._hover_fill = hover_fill
        if border_color is not None:
            self._border_color = border_color
        if disabled is not None:
            self._disabled = disabled
            self.configure(cursor="" if disabled else "hand2")
        self._redraw()

    def _on_enter(self, _):
        if not self._disabled:
            self._hovered = True
            self._redraw()

    def _on_leave(self, _):
        self._hovered = False
        self._redraw()

    def _on_click(self, _):
        if not self._disabled and self._command:
            self._command()

    def _redraw(self):
        self.delete("all")
        w = max(20, self.winfo_width())
        h = max(20, self.winfo_height())
        r = min(self._radius, h // 2, w // 2)
        fill = self._hover_fill if (self._hovered and not self._disabled) else self._bg_fill
        outline = self._border_color or fill

        # Draw crisp rounded rectangle using polygon with smooth arcs
        pts = [
            r, 1, w - r, 1, w - 1, 1, w - 1, r,
            w - 1, h - r, w - 1, h - 1, w - r, h - 1, r, h - 1,
            1, h - 1, 1, h - r, 1, r, 1, 1
        ]
        self.create_polygon(pts, smooth=True, fill=fill, outline=outline, width=1 if self._border_color else 0)
        self.create_text(w // 2, h // 2, text=self._text, fill=self._fg_text, font=self._font)


class WiFiAudioDesktopApp(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title("WiFi Audio")
        self.geometry("500x720")
        self.minsize(460, 620)
        self.configure(bg=BG_DARK)

        self.mode = "host"
        self.is_active = False
        self.log_visible = False
        self.host_engine = None
        self.listener_engine = None
        self.sources = enumerate_audio_sources()
        self.virtual_sinks = enumerate_virtual_mic_sinks()
        self.local_ips = get_local_ips()

        self.var_pin = tk.StringVar()
        self.var_mic_sink = tk.StringVar(value=pick_default_virtual_sink(self.virtual_sinks))

        self._configure_styles()
        self._build_ui()

    def _configure_styles(self):
        style = ttk.Style(self)
        style.theme_use("clam")
        style.configure(
            "TCombobox",
            fieldbackground=CARD_BG,
            background=CARD_BG,
            foreground=TEXT_PRIMARY,
            bordercolor=BORDER,
            arrowcolor=TEXT_PRIMARY,
            padding=6,
        )
        style.map("TCombobox", fieldbackground=[("readonly", CARD_BG)], selectbackground=[("readonly", CARD_BG)])

    def _build_ui(self):
        self.root_stack = tk.Frame(self, bg=BG_DARK)
        self.root_stack.pack(fill=tk.BOTH, expand=True)

        self.home_screen = tk.Frame(self.root_stack, bg=BG_DARK)
        self.settings_screen = tk.Frame(self.root_stack, bg=BG_DARK)

        self._build_home_screen()
        self._build_settings_screen()

        self.home_screen.pack(fill=tk.BOTH, expand=True)

    def _make_card(self, parent, padx=16, pady=14):
        return tk.Frame(parent, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1, padx=padx, pady=pady)

    def _build_home_screen(self):
        # Header Bar matching Android
        hdr = tk.Frame(self.home_screen, bg=BG_DARK, padx=20, pady=14)
        hdr.pack(fill=tk.X)

        title_col = tk.Frame(hdr, bg=BG_DARK)
        title_col.pack(side=tk.LEFT)
        tk.Label(title_col, text="WiFi Audio", font=(FONT_FAMILY, 16, "bold"), fg=WHITE, bg=BG_DARK).pack(anchor="w")
        tk.Label(title_col, text=f"Local network bridge ({OS_NAME})", font=(FONT_FAMILY, 9), fg=TEXT_SECONDARY, bg=BG_DARK).pack(anchor="w")

        hdr_right = tk.Frame(hdr, bg=BG_DARK)
        hdr_right.pack(side=tk.RIGHT)

        self.lbl_live = tk.Label(
            hdr_right, text="• LIVE", font=(MONO_FAMILY, 9, "bold"),
            fg=ACCENT_GREEN, bg="#102A22", padx=10, pady=4
        )

        self.btn_settings = PillButton(
            hdr_right, text="Settings", command=self.open_settings_screen,
            bg_fill=CARD_BG, fg_text=TEXT_PRIMARY, hover_fill=CARD_HOVER,
            border_color=BORDER, radius=16, height=34, width=82,
            font_spec=(FONT_FAMILY, 9, "bold"), parent_bg=BG_DARK
        )
        self.btn_settings.pack(side=tk.RIGHT)

        body = tk.Frame(self.home_screen, bg=BG_DARK, padx=18)
        body.pack(fill=tk.BOTH, expand=True)

        # Segmented Pill Switcher (Host / Listener)
        mode_bar = tk.Frame(body, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1, padx=4, pady=4)
        mode_bar.pack(fill=tk.X, pady=(0, 14))

        mode_row = tk.Frame(mode_bar, bg=SURFACE)
        mode_row.pack(fill=tk.X)
        mode_row.columnconfigure(0, weight=1)
        mode_row.columnconfigure(1, weight=1)

        self.btn_mode_host = PillButton(
            mode_row, text="Host", command=lambda: self.switch_mode("host"),
            bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER,
            radius=12, height=40, font_spec=(FONT_FAMILY, 10, "bold"), parent_bg=SURFACE
        )
        self.btn_mode_host.grid(row=0, column=0, sticky="ew", padx=(0, 3))

        self.btn_mode_listen = PillButton(
            mode_row, text="Listener", command=lambda: self.switch_mode("listener"),
            bg_fill=SURFACE, fg_text=TEXT_SECONDARY, hover_fill=CARD_BG,
            radius=12, height=40, font_spec=(FONT_FAMILY, 10, "bold"), parent_bg=SURFACE
        )
        self.btn_mode_listen.grid(row=0, column=1, sticky="ew", padx=(3, 0))

        self.mode_container = tk.Frame(body, bg=BG_DARK)
        self.mode_container.pack(fill=tk.X)

        self.host_panel = tk.Frame(self.mode_container, bg=BG_DARK)
        self.listener_panel = tk.Frame(self.mode_container, bg=BG_DARK)

        # --- HOST PANEL ---
        src_card = self._make_card(self.host_panel)
        src_card.pack(fill=tk.X, pady=(0, 10))
        tk.Label(src_card, text="AUDIO SOURCE", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w")
        self.var_source = tk.StringVar(value=self.sources[0][0])
        self.dd_source = ttk.Combobox(src_card, textvariable=self.var_source, values=[s[0] for s in self.sources], state="readonly")
        self.dd_source.pack(fill=tk.X, pady=(6, 0))

        ip_card = self._make_card(self.host_panel)
        ip_card.pack(fill=tk.X, pady=(0, 10))
        ip_left = tk.Frame(ip_card, bg=SURFACE)
        ip_left.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        tk.Label(ip_left, text="HOST ADDRESS", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w")
        self.lbl_host_ip = tk.Label(ip_left, text=f"{self.local_ips[0]}:8080", font=(MONO_FAMILY, 14, "bold"), fg=WHITE, bg=SURFACE)
        self.lbl_host_ip.pack(anchor="w", pady=(2, 8))

        PillButton(
            ip_left, text="Copy", command=self.copy_address,
            bg_fill=CARD_BG, fg_text=TEXT_PRIMARY, hover_fill=CARD_HOVER,
            border_color=BORDER, radius=14, height=34, width=74,
            font_spec=(FONT_FAMILY, 9, "bold"), parent_bg=SURFACE
        ).pack(anchor="w")

        if HAS_QR:
            qr_col = tk.Frame(ip_card, bg=SURFACE)
            qr_col.pack(side=tk.RIGHT, padx=(10, 0))
            self.qr_canvas = tk.Canvas(qr_col, width=108, height=108, bg=WHITE, highlightthickness=0)
            self.qr_canvas.pack()
            tk.Label(qr_col, text="Scan on phone", font=(FONT_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE).pack(pady=(4, 0))
            self._draw_host_qr(f"http://{self.local_ips[0]}:{HTTP_PORT}")

        mic_card = self._make_card(self.host_panel, pady=12)
        mic_card.pack(fill=tk.X, pady=(0, 14))
        tk.Label(mic_card, text="MIC BRIDGE (PHONE BT MIC -> PC MEET)", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w")
        sink_txt = self.var_mic_sink.get()
        self.lbl_mic_status = tk.Label(
            mic_card,
            text=f"Virtual Mic Sink: {sink_txt}" if sink_txt != "Disabled" else "Virtual Mic Sink: Not configured (see Settings)",
            font=(FONT_FAMILY, 9), fg=TEXT_PRIMARY, bg=SURFACE
        )
        self.lbl_mic_status.pack(anchor="w", pady=(4, 0))

        self.btn_host_cta = PillButton(
            self.host_panel, text="Start streaming", command=self.toggle_host,
            bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER,
            radius=26, height=52, font_spec=(FONT_FAMILY, 11, "bold"), parent_bg=BG_DARK
        )
        self.btn_host_cta.pack(fill=tk.X)

        self.lbl_clients = tk.Label(self.host_panel, text="0 clients connected", font=(MONO_FAMILY, 9), fg=TEXT_SECONDARY, bg=BG_DARK)
        self.lbl_clients.pack(pady=(8, 0))

        # --- LISTENER PANEL ---
        self.btn_scan = PillButton(
            self.listener_panel, text="Scan for nearby hosts", command=self.scan_hosts,
            bg_fill=ACCENT_GREEN, fg_text=WHITE, hover_fill="#0D8C6D",
            border_color="", radius=22, height=44, font_spec=(FONT_FAMILY, 10, "bold"), parent_bg=BG_DARK
        )
        self.btn_scan.pack(fill=tk.X, pady=(0, 10))

        conn_card = self._make_card(self.listener_panel)
        conn_card.pack(fill=tk.X, pady=(0, 10))
        tk.Label(conn_card, text="HOST IP ADDRESS", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w")
        self.var_target_ip = tk.StringVar()
        self.entry_ip = tk.Entry(
            conn_card, textvariable=self.var_target_ip, font=(MONO_FAMILY, 12),
            bg=CARD_BG, fg=WHITE, insertbackground=WHITE, bd=0,
            highlightbackground=BORDER, highlightthickness=1
        )
        self.entry_ip.pack(fill=tk.X, ipady=8, pady=(6, 14))

        self.btn_listen_cta = PillButton(
            conn_card, text="Connect", command=self.toggle_listener,
            bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER,
            radius=26, height=52, font_spec=(FONT_FAMILY, 11, "bold"), parent_bg=SURFACE
        )
        self.btn_listen_cta.pack(fill=tk.X)

        vol_card = self._make_card(self.listener_panel, pady=12)
        vol_card.pack(fill=tk.X)
        tk.Label(vol_card, text="VOLUME", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w")
        self.vol_scale = tk.Scale(
            vol_card, from_=0, to=100, orient=tk.HORIZONTAL,
            bg=SURFACE, fg=WHITE, troughcolor=CARD_BG, activebackground=WHITE,
            highlightthickness=0, bd=0, command=self.on_volume_change
        )
        self.vol_scale.set(85)
        self.vol_scale.pack(fill=tk.X)

        self.host_panel.pack(fill=tk.X)

        # Audio Level Bar
        meter_box = tk.Frame(body, bg=BG_DARK, pady=10)
        meter_box.pack(fill=tk.X)
        self.canvas_meter = tk.Canvas(meter_box, height=6, bg=SURFACE, highlightthickness=1, highlightbackground=BORDER)
        self.canvas_meter.pack(fill=tk.X)

        # Collapsible System Log matching Android
        log_card = self._make_card(body, padx=14, pady=12)
        log_card.pack(fill=tk.X, pady=(0, 14))

        log_hdr = tk.Frame(log_card, bg=SURFACE, cursor="hand2")
        log_hdr.pack(fill=tk.X)
        tk.Label(log_hdr, text="• SYSTEM LOG", font=(MONO_FAMILY, 8, "bold"), fg=ACCENT_GREEN, bg=SURFACE).pack(side=tk.LEFT)
        self.lbl_log_toggle = tk.Label(log_hdr, text="Show", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE)
        self.lbl_log_toggle.pack(side=tk.RIGHT)

        log_hdr.bind("<Button-1>", lambda e: self.toggle_log())
        for child in log_hdr.winfo_children():
            child.bind("<Button-1>", lambda e: self.toggle_log())

        self.log_body = tk.Frame(log_card, bg=SURFACE)
        self.txt_log = tk.Text(
            self.log_body, height=5, bg=SURFACE, fg=ACCENT_GREEN,
            font=(MONO_FAMILY, 8), bd=0, highlightthickness=0, state=tk.DISABLED
        )
        self.txt_log.pack(fill=tk.BOTH, expand=True, pady=(8, 0))
        self.log("Status: Idle")

    def _build_settings_screen(self):
        hdr = tk.Frame(self.settings_screen, bg=BG_DARK, padx=14, pady=14)
        hdr.pack(fill=tk.X)

        PillButton(
            hdr, text="<- Back", command=self.close_settings_screen,
            bg_fill=CARD_BG, fg_text=TEXT_PRIMARY, hover_fill=CARD_HOVER,
            border_color=BORDER, radius=14, height=34, width=76,
            font_spec=(FONT_FAMILY, 9, "bold"), parent_bg=BG_DARK
        ).pack(side=tk.LEFT)

        tk.Label(hdr, text="Settings", font=(FONT_FAMILY, 16, "bold"), fg=WHITE, bg=BG_DARK).pack(side=tk.LEFT, padx=(12, 0))

        content = tk.Frame(self.settings_screen, bg=BG_DARK, padx=18)
        content.pack(fill=tk.BOTH, expand=True)

        # Appearance
        tk.Label(content, text="APPEARANCE", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=BG_DARK).pack(anchor="w", pady=(6, 4))
        app_card = self._make_card(content)
        app_card.pack(fill=tk.X, pady=(0, 14))
        theme_row = tk.Frame(app_card, bg=SURFACE)
        theme_row.pack(fill=tk.X)

        theme_txt = tk.Frame(theme_row, bg=SURFACE)
        theme_txt.pack(side=tk.LEFT, fill=tk.X, expand=True)
        tk.Label(theme_txt, text="Dark theme", font=(FONT_FAMILY, 10, "bold"), fg=WHITE, bg=SURFACE).pack(anchor="w")
        self.lbl_theme_hint = tk.Label(theme_txt, text="Toggle off to try Light mode", font=(FONT_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE)
        self.lbl_theme_hint.pack(anchor="w")

        self.dark_mode_on = True
        self.theme_switch = tk.Canvas(theme_row, width=48, height=26, bg=SURFACE, highlightthickness=0, cursor="hand2")
        self.theme_switch.pack(side=tk.RIGHT)
        self.theme_switch.bind("<Button-1>", lambda e: self.toggle_theme_joke())
        self._draw_theme_switch()

        # Session PIN
        tk.Label(content, text="SECURITY & SESSION PIN", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=BG_DARK).pack(anchor="w", pady=(0, 4))
        pin_card = self._make_card(content)
        pin_card.pack(fill=tk.X, pady=(0, 14))
        tk.Label(pin_card, text="Optional 4-8 digit PIN (applies to Host and Listener)", font=(FONT_FAMILY, 9), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w", pady=(0, 6))
        tk.Entry(
            pin_card, textvariable=self.var_pin, show="*", font=(MONO_FAMILY, 11),
            bg=CARD_BG, fg=WHITE, insertbackground=WHITE, bd=0,
            highlightbackground=BORDER, highlightthickness=1
        ).pack(fill=tk.X, ipady=6)

        # Virtual Mic (Google Meet / Calls)
        tk.Label(content, text="PHONE BLUETOOTH MIC BRIDGE (GOOGLE MEET)", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=BG_DARK).pack(anchor="w", pady=(0, 4))
        mic_card = self._make_card(content)
        mic_card.pack(fill=tk.X, pady=(0, 14))
        tk.Label(mic_card, text="Virtual Mic Sink (select matching input in Meet/Zoom):", font=(FONT_FAMILY, 9), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w", pady=(0, 6))
        self.dd_mic_sink = ttk.Combobox(mic_card, textvariable=self.var_mic_sink, values=self.virtual_sinks, state="readonly")
        self.dd_mic_sink.pack(fill=tk.X, pady=(0, 8))
        self.dd_mic_sink.bind("<<ComboboxSelected>>", lambda e: self._refresh_mic_label())

        if OS_NAME == "Linux" and shutil.which("pactl"):
            PillButton(
                mic_card, text="Create Ubuntu Virtual Mic", command=self.create_ubuntu_virtual_mic,
                bg_fill=CARD_BG, fg_text=TEXT_PRIMARY, hover_fill=CARD_HOVER,
                border_color=BORDER, radius=12, height=36, font_spec=(FONT_FAMILY, 9, "bold"), parent_bg=SURFACE
            ).pack(fill=tk.X)
        elif len(self.virtual_sinks) <= 1:
            tk.Label(
                mic_card,
                text="Install VB-Audio Virtual Cable (Windows) or BlackHole (macOS) for Meet/Zoom.",
                font=(FONT_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE, wraplength=400, justify=tk.LEFT
            ).pack(anchor="w")

        # About
        tk.Label(content, text="ABOUT", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=BG_DARK).pack(anchor="w", pady=(0, 4))
        about_card = self._make_card(content)
        about_card.pack(fill=tk.X)
        tk.Label(about_card, text="WiFi Audio Streamer v2.2.1 • Cross-Platform", font=(MONO_FAMILY, 9), fg=TEXT_PRIMARY, bg=SURFACE).pack(anchor="w")
        tk.Label(about_card, text=f"OS: {platform.platform()}", font=(MONO_FAMILY, 8), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w", pady=(4, 0))

    def _refresh_mic_label(self):
        sink = self.var_mic_sink.get()
        self.lbl_mic_status.configure(
            text=f"Virtual Mic Sink: {sink}" if sink != "Disabled" else "Virtual Mic Sink: Not configured (see Settings)"
        )

    def create_ubuntu_virtual_mic(self):
        try:
            subprocess.run(["pactl", "load-module", "module-null-sink", "sink_name=WiFiAudioSink",
                            "sink_properties=device.description=WiFiAudio_Virtual_Speaker"], check=True)
            subprocess.run(["pactl", "load-module", "module-remap-source", "master=WiFiAudioSink.monitor",
                            "source_name=WiFiAudioMic", "source_properties=device.description=WiFiAudio_Virtual_Mic"], check=True)
            self.virtual_sinks = enumerate_virtual_mic_sinks()
            self.dd_mic_sink.configure(values=self.virtual_sinks)
            for s in self.virtual_sinks:
                if "wifiaudio" in s.lower():
                    self.var_mic_sink.set(s)
                    self._refresh_mic_label()
            messagebox.showinfo("Virtual Mic Created", "Select 'WiFiAudio_Virtual_Mic' as Microphone in Chrome / Google Meet.")
        except Exception as e:
            messagebox.showerror("Setup Failed", f"Could not create Pulse/PipeWire virtual mic: {e}")

    def toggle_log(self):
        self.log_visible = not self.log_visible
        if self.log_visible:
            self.log_body.pack(fill=tk.X)
            self.lbl_log_toggle.configure(text="Hide")
        else:
            self.log_body.pack_forget()
            self.lbl_log_toggle.configure(text="Show")

    def open_settings_screen(self):
        self.home_screen.pack_forget()
        self.settings_screen.pack(fill=tk.BOTH, expand=True)

    def close_settings_screen(self):
        self.settings_screen.pack_forget()
        self.home_screen.pack(fill=tk.BOTH, expand=True)

    def _draw_theme_switch(self):
        c = self.theme_switch
        c.delete("all")
        if self.dark_mode_on:
            # ON = White pill track + black knob on right
            c.create_polygon([13, 1, 35, 1, 47, 1, 47, 13, 47, 25, 35, 25, 13, 25, 1, 25, 1, 13, 1, 1],
                             smooth=True, fill=WHITE, outline=WHITE)
            c.create_oval(25, 4, 43, 22, fill=BLACK, outline="")
        else:
            # Briefly OFF = Dark pill track + gray knob on left
            c.create_polygon([13, 1, 35, 1, 47, 1, 47, 13, 47, 25, 35, 25, 13, 25, 1, 25, 1, 13, 1, 1],
                             smooth=True, fill=CARD_BG, outline=BORDER)
            c.create_oval(5, 4, 23, 22, fill=TEXT_SECONDARY, outline="")

    def toggle_theme_joke(self):
        if not self.dark_mode_on:
            return
        self.dark_mode_on = False
        self._draw_theme_switch()
        self.lbl_theme_hint.configure(text="Nice try — developers don't like light.", fg=TEXT_PRIMARY)

        def snap_back():
            self.dark_mode_on = True
            self._draw_theme_switch()

        self.after(280, snap_back)

    def ask_pin_dialog(self, host_ip, reconnect=True):
        """Show a monochrome modal asking for the Host PIN."""
        win = tk.Toplevel(self)
        win.title("Host PIN Required")
        win.configure(bg=BG_DARK)
        win.geometry("320x185")
        win.resizable(False, False)
        win.transient(self)
        win.grab_set()

        card = tk.Frame(win, bg=SURFACE, padx=18, pady=16)
        card.pack(fill=tk.BOTH, expand=True)

        tk.Label(card, text="Host PIN required", font=(FONT_FAMILY, 12, "bold"), fg=WHITE, bg=SURFACE).pack(anchor="w")
        msg = f"Enter the PIN shown on {host_ip}:" if host_ip else "Enter the 4-8 digit session PIN:"
        tk.Label(card, text=msg, font=(FONT_FAMILY, 9), fg=TEXT_SECONDARY, bg=SURFACE).pack(anchor="w", pady=(2, 8))

        pin_var = tk.StringVar(value=self.var_pin.get())
        ent = tk.Entry(card, textvariable=pin_var, show="*", font=(MONO_FAMILY, 12),
                       bg=CARD_BG, fg=WHITE, insertbackground=WHITE, bd=0,
                       highlightbackground=BORDER, highlightthickness=1)
        ent.pack(fill=tk.X, ipady=6, pady=(0, 14))
        ent.focus_set()

        def submit(_=None):
            val = pin_var.get().strip()
            if not (val.isdigit() and 4 <= len(val) <= 8):
                messagebox.showerror("Invalid PIN", "Enter 4 to 8 digits.", parent=win)
                return
            self.var_pin.set(val)
            win.destroy()
            if reconnect and not self.is_active and host_ip:
                self.var_target_ip.set(host_ip)
                self.toggle_listener()

        ent.bind("<Return>", submit)

        btn_row = tk.Frame(card, bg=SURFACE)
        btn_row.pack(fill=tk.X)
        btn_row.columnconfigure(0, weight=1)
        btn_row.columnconfigure(1, weight=1)

        PillButton(
            btn_row, text="Cancel", command=win.destroy,
            bg_fill=CARD_BG, fg_text=TEXT_PRIMARY, hover_fill=CARD_HOVER,
            border_color=BORDER, radius=14, height=38, font_spec=(FONT_FAMILY, 9, "bold"), parent_bg=SURFACE
        ).grid(row=0, column=0, sticky="ew", padx=(0, 6))

        PillButton(
            btn_row, text="Connect" if reconnect else "Save", command=submit,
            bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER,
            radius=14, height=38, font_spec=(FONT_FAMILY, 9, "bold"), parent_bg=SURFACE
        ).grid(row=0, column=1, sticky="ew", padx=(6, 0))

    def switch_mode(self, mode):
        if self.is_active:
            return
        self.mode = mode
        if mode == "host":
            self.btn_mode_host.set_style(bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER)
            self.btn_mode_listen.set_style(bg_fill=SURFACE, fg_text=TEXT_SECONDARY, hover_fill=CARD_BG)
            self.listener_panel.pack_forget()
            self.host_panel.pack(fill=tk.X)
        else:
            self.btn_mode_listen.set_style(bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER)
            self.btn_mode_host.set_style(bg_fill=SURFACE, fg_text=TEXT_SECONDARY, hover_fill=CARD_BG)
            self.host_panel.pack_forget()
            self.listener_panel.pack(fill=tk.X)

    def toggle_host(self):
        if not self.is_active:
            pin = self.var_pin.get().strip()
            if pin and (not pin.isdigit() or not (4 <= len(pin) <= 8)):
                messagebox.showerror("Invalid PIN", "Use 4 to 8 digits for the session PIN.")
                return
            sel_label = self.var_source.get()
            kind, dev_id = "auto", ""
            for lbl, k, i in self.sources:
                if lbl == sel_label:
                    kind, dev_id = k, i
                    break
            self.host_engine = DesktopHostEngine(
                kind, dev_id, pin=pin, mic_sink_name=self.var_mic_sink.get(),
                log_cb=lambda m: self.after(0, self.log, m),
                level_cb=lambda v: self.after(0, self.draw_level, v),
                clients_cb=lambda c: self.after(0, self.lbl_clients.configure, {"text": f"{c} client(s) connected"}),
                mic_status_cb=lambda m: self.after(0, self.lbl_mic_status.configure, {"text": m})
            )
            self.host_engine.start()
            self.is_active = True
            self.btn_host_cta.set_style(text="Stop streaming", bg_fill=ACCENT_RED, fg_text=WHITE, hover_fill=ACCENT_RED_HOVER)
            self.lbl_live.pack(side=tk.LEFT, padx=(0, 8))
            self.dd_source.configure(state="disabled")
        else:
            if self.host_engine:
                self.host_engine.stop()
                self.host_engine = None
            self.is_active = False
            self.btn_host_cta.set_style(text="Start streaming", bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER)
            self.lbl_live.pack_forget()
            self.dd_source.configure(state="readonly")

    def toggle_listener(self):
        if not self.is_active:
            ip = self.var_target_ip.get().strip()
            if not ip:
                messagebox.showwarning("Missing IP", "Enter or scan a host IP address first.")
                return
            pin = self.var_pin.get().strip()
            self.listener_engine = DesktopListenerEngine(
                ip, pin=pin,
                log_cb=lambda m: self.after(0, self.log, m),
                level_cb=lambda v: self.after(0, self.draw_level, v),
                on_stop=lambda: self.after(0, self._reset_listener_ui),
                on_pin_required=lambda target: self.after(0, self._on_pin_rejected, target)
            )
            self.listener_engine.volume = self.vol_scale.get() / 100.0
            self.listener_engine.start()
            self.is_active = True
            self.btn_listen_cta.set_style(text="Disconnect", bg_fill=ACCENT_RED, fg_text=WHITE, hover_fill=ACCENT_RED_HOVER)
            self.lbl_live.pack(side=tk.LEFT, padx=(0, 8))
        else:
            if self.listener_engine:
                self.listener_engine.stop()
            self._reset_listener_ui()

    def _on_pin_rejected(self, target_ip):
        if self.listener_engine:
            self.listener_engine.stop()
        self._reset_listener_ui()
        self.ask_pin_dialog(target_ip, reconnect=True)

    def _reset_listener_ui(self):
        self.listener_engine = None
        self.is_active = False
        self.btn_listen_cta.set_style(text="Connect", bg_fill=WHITE, fg_text=BLACK, hover_fill=WHITE_HOVER)
        self.lbl_live.pack_forget()

    def _draw_host_qr(self, url):
        if not HAS_QR or not hasattr(self, "qr_canvas"):
            return
        self.qr_canvas.delete("all")
        qr = qrcode.QRCode(border=2, box_size=1)
        qr.add_data(url)
        qr.make(fit=True)
        matrix = qr.get_matrix()
        n = len(matrix)
        size = 108
        cell = size / n
        for r, row in enumerate(matrix):
            for c, val in enumerate(row):
                if val:
                    x0 = int(c * cell)
                    y0 = int(r * cell)
                    x1 = int((c + 1) * cell)
                    y1 = int((r + 1) * cell)
                    self.qr_canvas.create_rectangle(x0, y0, x1, y1, fill="#000000", outline="")

    def scan_hosts(self):
        self.btn_scan.set_style(text="Scanning Wi-Fi...", disabled=True)

        def worker():
            hosts = scan_nearby_hosts()
            self.after(0, self._on_scan_done, hosts)

        threading.Thread(target=worker, daemon=True).start()

    def _on_scan_done(self, hosts):
        self.btn_scan.set_style(text="Scan for nearby hosts", disabled=False)
        if not hosts:
            self.log("Nearby scan: No hosts found on Wi-Fi.")
            messagebox.showinfo("Nearby Scan", "No hosts found. Make sure the host is running on the same Wi-Fi.")
            return
        if len(hosts) == 1:
            ip, name = next(iter(hosts.items()))
            self.var_target_ip.set(ip)
            self.log(f"Found host: {name} ({ip})")
        else:
            win = tk.Toplevel(self)
            win.title("Select Host")
            win.configure(bg=BG_DARK)
            win.geometry("320x260")
            tk.Label(win, text="Discovered Hosts", font=(FONT_FAMILY, 11, "bold"), fg=WHITE, bg=BG_DARK, pady=12).pack()
            for ip, name in hosts.items():
                PillButton(
                    win, text=f"{name} ({ip})",
                    command=lambda chosen=ip: (self.var_target_ip.set(chosen), win.destroy()),
                    bg_fill=CARD_BG, fg_text=TEXT_PRIMARY, hover_fill=CARD_HOVER,
                    border_color=BORDER, radius=14, height=38, font_spec=(MONO_FAMILY, 9), parent_bg=BG_DARK
                ).pack(fill=tk.X, padx=16, pady=4)

    def on_volume_change(self, val):
        if self.listener_engine:
            self.listener_engine.volume = float(val) / 100.0

    def copy_address(self):
        addr = f"http://{self.local_ips[0]}:{HTTP_PORT}"
        self.clipboard_clear()
        self.clipboard_append(addr)
        self.log(f"Copied address: {addr}")

    def draw_level(self, val):
        self.canvas_meter.delete("all")
        w = self.canvas_meter.winfo_width()
        fill = int(w * max(0.0, min(1.0, val)))
        if fill > 0:
            color = ACCENT_RED if val > 0.88 else ACCENT_GREEN
            self.canvas_meter.create_rectangle(0, 0, fill, 6, fill=color, outline="")

    def log(self, msg):
        self.txt_log.configure(state=tk.NORMAL)
        self.txt_log.insert(tk.END, f"[{time.strftime('%H:%M:%S')}] {msg}\n")
        self.txt_log.see(tk.END)
        self.txt_log.configure(state=tk.DISABLED)

    def on_close(self):
        if self.host_engine:
            self.host_engine.stop()
        if self.listener_engine:
            self.listener_engine.stop()
        self.destroy()


def main():
    app = WiFiAudioDesktopApp()
    app.protocol("WM_DELETE_WINDOW", app.on_close)
    app.mainloop()


if __name__ == "__main__":
    main()
