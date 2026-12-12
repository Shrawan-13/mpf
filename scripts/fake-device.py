#!/usr/bin/env python3
"""Fake MPF dev-client device for testing `mpf dev` without Android.

Connects to the dev server, sends hello, prints every server message,
and acks welcome/reload bundles as applied (simulating a successful
Lua run). Usage: fake-device.py [port] [host]
"""
import json
import os
import socket
import sys

port = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
host = sys.argv[2] if len(sys.argv) > 2 else "127.0.0.1"

sock = socket.create_connection((host, port), timeout=30)
f = sock.makefile("rwb", buffering=0)


def send(obj):
    line = (json.dumps(obj) + "\n").encode()
    f.write(line)
    print("->>", line.decode().strip()[:200], flush=True)


send({"type": "hello", "protocol": 1, "clientVersion": "fake-1", "project": "fake-device"})

while True:
    line = f.readline()
    if not line:
        print("connection closed by server", flush=True)
        break
    text = line.decode().strip()
    print("<<-", text[:500], flush=True)
    try:
        msg = json.loads(text)
    except json.JSONDecodeError:
        continue
    if msg.get("type") in ("welcome", "reload"):
        send({"type": "applied", "bundleId": msg.get("bundleId"), "ok": True, "error": None})
        if os.environ.get("FAKE_EMIT_LOGS"):
            send({"type": "log", "level": "info", "tag": "lua",
                  "message": "hello from fake lua print"})
            send({"type": "log", "level": "error", "tag": "java",
                  "message": "createView(View): IllegalStateException: simulated test exception"})
