#!/usr/bin/env python3
# Copyright (c) 2026 PJ
# SPDX-License-Identifier: MIT
"""Stream a Hubitat hub websocket to stdout, one frame per line. Standard library only.

    hub-socket-stream.py <hub-host> [eventsocket|logsocket|zigbeeLogsocket|zwaveLogsocket]

With hub security on, set HUBITAT_USERNAME and HUBITAT_PASSWORD: the script logs in
(POST /login) and sends the HUBSESSION cookie with the websocket request, which
/eventsocket and /logsocket require from firmware 2.5.3. Without them it connects
with no cookie. When the connection drops it logs in again and reconnects.
"""
import base64
import http.client
import os
import re
import socket
import struct
import sys
import time
import urllib.parse


def login(host, username, password):
    """The HUBSESSION cookie of a successful login. A good login answers 302; a wrong
    password answers 200 and still sets a cookie, which the hub then refuses."""
    conn = http.client.HTTPConnection(host, 80, timeout=15)
    body = urllib.parse.urlencode({"username": username, "password": password})
    conn.request("POST", "/login", body, {"Content-Type": "application/x-www-form-urlencoded"})
    resp = conn.getresponse()
    resp.read()
    cookies = resp.msg.get_all("Set-Cookie") or []
    conn.close()
    if resp.status != 302:
        raise SystemExit(f"login refused (HTTP {resp.status}): check the username and password")
    for c in cookies:
        m = re.match(r"\s*(HUBSESSION=[^;]+)", c)
        if m:
            return m.group(1)
    raise SystemExit("login answered 302 but set no HUBSESSION cookie")


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("connection closed")
        buf += chunk
    return buf


def send_frame(sock, opcode, payload=b""):
    # Client frames must be masked (RFC 6455 5.3).
    mask = os.urandom(4)
    header = bytes([0x80 | opcode])
    n = len(payload)
    if n < 126:
        header += bytes([0x80 | n])
    elif n < 65536:
        header += bytes([0x80 | 126]) + struct.pack(">H", n)
    else:
        header += bytes([0x80 | 127]) + struct.pack(">Q", n)
    sock.sendall(header + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))


def stream(host, path, cookie):
    """Print text messages until the connection ends; returns (close code, reason)."""
    sock = socket.create_connection((host, 80), timeout=15)
    key = base64.b64encode(os.urandom(16)).decode()
    request = (f"GET /{path} HTTP/1.1\r\nHost: {host}\r\nUpgrade: websocket\r\n"
               f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n")
    if cookie:
        request += f"Cookie: {cookie}\r\n"
    sock.sendall((request + "\r\n").encode())
    head = b""
    while b"\r\n\r\n" not in head:
        head += recv_exact(sock, 1)
    if not head.startswith(b"HTTP/1.1 101"):
        raise ConnectionError(f"upgrade refused: {head.splitlines()[0].decode(errors='replace')}")
    sock.settimeout(None)
    message = b""
    while True:
        b1, b2 = recv_exact(sock, 2)
        opcode, n = b1 & 0x0F, b2 & 0x7F
        if n == 126:
            n = struct.unpack(">H", recv_exact(sock, 2))[0]
        elif n == 127:
            n = struct.unpack(">Q", recv_exact(sock, 8))[0]
        payload = recv_exact(sock, n)          # server frames are not masked
        if opcode in (0x0, 0x1):               # continuation, text
            message += payload
            if b1 & 0x80:                      # FIN
                print(message.decode("utf-8", errors="replace"), flush=True)
                message = b""
        elif opcode == 0x8:                    # close
            code = struct.unpack(">H", payload[:2])[0] if len(payload) >= 2 else None
            send_frame(sock, 0x8, payload[:2])
            sock.close()
            return code, payload[2:].decode(errors="replace")
        elif opcode == 0x9:                    # ping
            send_frame(sock, 0xA, payload)


def main():
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    host = sys.argv[1]
    path = sys.argv[2] if len(sys.argv) > 2 else "eventsocket"
    user, password = os.environ.get("HUBITAT_USERNAME"), os.environ.get("HUBITAT_PASSWORD")
    delay = 5
    while True:
        started = time.monotonic()
        try:
            cookie = login(host, user, password) if user and password else None
            code, reason = stream(host, path, cookie)
            print(f"closed: {code} {reason}", file=sys.stderr, flush=True)
            if code == 1008 and not cookie:
                raise SystemExit("the hub requires a login: set HUBITAT_USERNAME and HUBITAT_PASSWORD")
        except BrokenPipeError:
            raise                              # stdout closed: stop, don't reconnect
        except (OSError, ConnectionError) as e:
            print(f"disconnected: {e}", file=sys.stderr, flush=True)
        delay = 5 if time.monotonic() - started > 60 else min(delay * 2, 300)
        time.sleep(delay)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except BrokenPipeError:
        # The reader went away (e.g. `| head`): exit quietly, without the flush error.
        os.dup2(os.open(os.devnull, os.O_WRONLY), sys.stdout.fileno())
