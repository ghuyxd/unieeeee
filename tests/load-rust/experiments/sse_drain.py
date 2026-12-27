"""Hold many section streams open and discard what arrives, so the reader is never the bottleneck."""
import json
import socket
import sys
import time

connections, seconds = int(sys.argv[1]), float(sys.argv[2])
ctx = json.load(open("/work/bench-context.json"))
socks = []
for i in range(connections):
    s = socket.create_connection(("sse-gateway", 8083), timeout=15)
    token = ctx["students"][i % len(ctx["students"])]["token"]
    s.sendall(f"GET /api/v1/sse/sections/{ctx['termId']} HTTP/1.1\r\nHost: sse-gateway\r\n"
              f"Authorization: Bearer {token}\r\nAccept: text/event-stream\r\n\r\n".encode())
    if b" 200 " not in s.recv(4096).split(b"\r\n")[0]:
        sys.exit("stream refused")
    s.setblocking(False)
    socks.append(s)
print("ready", flush=True)

events = resyncs = closed = 0
slowest_pass = 0.0
end = time.monotonic() + seconds
while time.monotonic() < end:
    began = time.monotonic()
    for s in socks[:]:
        try:
            data = s.recv(262144)
        except BlockingIOError:
            continue
        if not data:
            closed += 1
            socks.remove(s)
        events += data.count(b"event: section_seat_changed") + data.count(b"event:section_seat_changed")
        resyncs += data.count(b"resync_required")
    slowest_pass = max(slowest_pass, time.monotonic() - began)
    time.sleep(0.05)
print(json.dumps({"drained_events_per_s": round(events / seconds), "resyncs": resyncs, "closed": closed,
                  "slowest_pass_ms": round(slowest_pass * 1000)}))
