"""Run from the repo root with python pc-agent/deploy/smoke_ws.py."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import socket
import struct
import time
from urllib.parse import urlencode


def read_exact(stream, count):
    data = stream.read(count)
    if len(data) != count:
        raise EOFError("WebSocket ended early")
    return data


def send_frame(sock, opcode, body):
    assert len(body) < 126
    mask = os.urandom(4)
    masked = bytes(byte ^ mask[i % 4] for i, byte in enumerate(body))
    sock.sendall(bytes([0x80 | opcode, 0x80 | len(body)]) + mask + masked)


def read_message(stream, sock):
    while True:
        flags, length = read_exact(stream, 2)
        assert flags & 0x80 and not length & 0x80
        if length == 126:
            length = struct.unpack("!H", read_exact(stream, 2))[0]
        elif length == 127:
            length = struct.unpack("!Q", read_exact(stream, 8))[0]
        body = read_exact(stream, length)
        opcode = flags & 0x0F
        if opcode == 9:
            send_frame(sock, 10, body)
            continue
        return opcode, body


def jpeg_size(jpeg):
    offset = 2
    while offset + 8 < len(jpeg):
        marker, length = struct.unpack_from("!HH", jpeg, offset)
        if marker == 0xFFC0:
            height, width = struct.unpack_from("!HH", jpeg, offset + 5)
            return width, height
        assert marker >> 8 == 0xFF and length >= 2, "invalid JPEG header"
        offset += 2 + length
    raise ValueError("JPEG size marker missing")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout", type=int, default=45, help="seconds per frame")
    parser.add_argument("--frames", type=int, default=3)
    parser.add_argument("--input", action="store_true", help="send a zero-displacement cursor move")
    parser.add_argument("--query-token", action="store_true", help="authenticate via the WS query")
    options = parser.parse_args()
    assert options.frames >= 1
    host = "100.64.0.20:8791"
    path = "input" if options.input else "stream"
    key = base64.b64encode(os.urandom(16)).decode()
    token = Path(".token").read_text().strip()
    params = {} if options.input else {"fps": 15, "q": 65, "w": 1280}
    auth = f"Authorization: Bearer {token}\r\n"
    if options.query_token:
        params["token"] = token
        auth = ""
    if params:
        path += "?" + urlencode(params)
    with socket.create_connection(("100.64.0.20", 8791), timeout=5) as sock, sock.makefile("rb") as stream:
        sock.settimeout(options.timeout)
        sock.sendall((
            f"GET /api/control/{path} HTTP/1.1\r\nHost: {host}\r\n"
            "Connection: Upgrade\r\nUpgrade: websocket\r\n"
            f"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n"
            f"{auth}\r\n"
        ).encode())
        status = stream.readline().decode().strip()
        assert status.startswith("HTTP/1.1 101 "), status
        headers = {}
        for line in iter(stream.readline, b"\r\n"):
            name, value = line.decode().strip().split(":", 1)
            headers[name.lower()] = value.strip()
        accept = hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
        assert headers["sec-websocket-accept"] == base64.b64encode(accept).decode()
        if options.input:
            send_frame(sock, 1, b'{"t":"rel","dx":0,"dy":0}')
            send_frame(sock, 9, b"smoke")
            assert read_message(stream, sock) == (10, b"smoke")
            send_frame(sock, 8, b"")
            print("Input WebSocket accepted zero-displacement cursor move.")
            return
        opcode, data = read_message(stream, sock)
        assert opcode == 1
        source = json.loads(data)
        assert source["w"] > 0 and source["h"] > 0
        print(f"Source {source['w']}x{source['h']}", flush=True)
        times = []
        previous = None
        for index in range(options.frames):
            opcode, jpeg = read_message(stream, sock)
            assert opcode == 2 and jpeg.startswith(b"\xff\xd8") and jpeg.endswith(b"\xff\xd9")
            assert jpeg != previous, "repeated JPEG"
            previous = jpeg
            times.append(time.monotonic())
            width, height = jpeg_size(jpeg)
            assert width == min(source["w"], 1280) and height == source["h"] * width // source["w"]
            if index < 3:
                print(f"JPEG {index + 1}: {width}x{height}, {len(jpeg)} bytes", flush=True)
        if len(times) > 1:
            print(f"Changed-frame rate for {len(times)} frames: {(len(times) - 1) / (times[-1] - times[0]):.2f} fps")
        send_frame(sock, 8, b"")


if __name__ == "__main__":
    main()
