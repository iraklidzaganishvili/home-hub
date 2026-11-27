"""Measure video reception and input echo concurrently without sending mouse or key events."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import socket
import statistics
import subprocess
import time
from urllib.parse import urlencode

from smoke_ws import jpeg_size, read_message, send_frame


@contextmanager
def connect(host, port, path, token):
    key = base64.b64encode(os.urandom(16)).decode()
    with socket.create_connection((host, port), timeout=6) as sock, sock.makefile("rb") as stream:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.sendall((
            f"GET /api/control/{path} HTTP/1.1\r\nHost: {host}:{port}\r\n"
            "Connection: Upgrade\r\nUpgrade: websocket\r\n"
            f"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n"
            f"Authorization: Bearer {token}\r\n\r\n"
        ).encode())
        status = stream.readline().decode().strip()
        assert status.startswith("HTTP/1.1 101 "), status
        headers = {}
        while (line := stream.readline()) != b"\r\n":
            if not line:
                raise EOFError("WebSocket upgrade closed")
            name, value = line.decode().split(":", 1)
            headers[name.lower()] = value.strip()
        accept = hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
        assert headers["sec-websocket-accept"] == base64.b64encode(accept).decode()
        yield sock, stream
        send_frame(sock, 8, b"")


def nal_types(packet):
    return {match[1][0] & 31 for match in re.finditer(rb"\x00\x00\x01(.)", packet, re.DOTALL)}


def read_picture(sock, stream):
    deadline = time.monotonic() + 10
    while True:
        opcode, data = read_message(stream, sock)
        if opcode == 2:
            return data
        assert opcode == 1, f"expected picture, got WebSocket opcode {opcode}"
        status = json.loads(data)
        assert "status" in status, f"unexpected stream metadata: {status}"
        print(status["message"], flush=True)
        assert time.monotonic() < deadline, "timed out waiting for a picture"


def measure_input(host, port, token, seconds):
    samples = []
    with connect(host, port, "input", token) as (sock, stream):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            probe = len(samples)
            start = time.perf_counter()
            send_frame(sock, 1, json.dumps({"t": "ping", "id": probe}).encode())
            opcode, body = read_message(stream, sock)
            assert opcode == 1 and json.loads(body) == {"t": "pong", "id": probe}
            samples.append(1_000 * (time.perf_counter() - start))
            time.sleep(0.1)
    p95 = statistics.quantiles(samples, n=100, method="inclusive")[94]
    print(f"Input echo n={len(samples)} median={statistics.median(samples):.2f} ms p95={p95:.2f} ms max={max(samples):.2f} ms")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="100.64.0.20")
    parser.add_argument("--port", type=int, default=8791)
    parser.add_argument("--seconds", type=float, default=10)
    parser.add_argument("--height", type=int, default=1080, choices=(720, 1080, 1440))
    parser.add_argument("--mbps", type=int, default=16)
    parser.add_argument("--min-fps", type=float, default=55)
    parser.add_argument("--token-file", type=Path, default=Path(".token"))
    parser.add_argument("--ffprobe", action="store_true", help="read resolution from the H.264 bitstream")
    parser.add_argument("--jpeg", action="store_true", help="verify the fallback sends a valid JPEG")
    args = parser.parse_args()
    token = args.token_file.read_text().strip()
    query = urlencode({"fps": 60, "br": args.mbps, "h": args.height})
    endpoint = "stream?fps=24&q=70&w=1280" if args.jpeg else "video?" + query
    start = time.monotonic()
    with connect(args.host, args.port, endpoint, token) as (sock, stream):
        opcode, body = read_message(stream, sock)
        assert opcode == 1
        metadata = json.loads(body)
        first = read_picture(sock, stream)
        print(f"First picture in {1000 * (time.monotonic() - start):.0f} ms")
        if args.jpeg:
            assert first[:2] == b"\xff\xd8" and first[-2:] == b"\xff\xd9"
            print(f"JPEG fallback {jpeg_size(first)}, {len(first)} bytes")
            return

        assert metadata["codec"] == "h264" and metadata["h"] == args.height and metadata["fps"] == 60, metadata
        assert {5, 7, 8, 9} <= nal_types(first), "first picture lacks SPS, PPS or IDR"
        with ThreadPoolExecutor(max_workers=1) as worker:
            input_probe = worker.submit(measure_input, args.host, args.port, token, args.seconds)
            count = size = 0
            start = time.monotonic()
            elapsed = 0
            while elapsed < args.seconds:
                size += len(read_picture(sock, stream))
                count += 1
                elapsed = time.monotonic() - start
            fps = count / elapsed
            print(f"H.264 {metadata['w']}x{metadata['h']}: {count} frames over {elapsed:.2f}s "
                  f"({fps:.2f} fps), {8 * size / elapsed / 1_000_000:.2f} Mbps", flush=True)
            input_probe.result()
        assert fps >= args.min_fps, f"Expected at least {args.min_fps:.1f} fps"

        start = time.monotonic()
        send_frame(sock, 1, b"keyframe")
        while True:
            packet = read_picture(sock, stream)
            if {5, 7, 8} <= nal_types(packet):
                print(f"Received SPS/PPS + IDR after keyframe request in {1000 * (time.monotonic() - start):.0f} ms")
                break
            assert time.monotonic() - start < 2.0, "keyframe request timed out"

    if args.ffprobe:
        dimensions = subprocess.check_output([
            "ffprobe", "-v", "error", "-f", "h264", "-select_streams", "v:0",
            "-show_entries", "stream=width,height", "-of", "csv=p=0", "pipe:0",
        ], input=first).decode().strip()
        assert dimensions == f"{metadata['w']},{metadata['h']}", dimensions

if __name__ == "__main__":
    main()
