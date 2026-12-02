"""Minimal fake NanoKVM Go for exercising the app without hardware.

    uv run --with aiohttp tools/fake_kvm.py          # listens on :8080, password "admin"

In the emulator add the KVM as 10.0.2.2:8080. Implements login (Origin required), the HID
socket (reports are logged), pointer-mode, stream mode and the H.264/H.265 direct streams
(an ffmpeg test pattern with 12.5% pillarbox bars). GET /fake/nosignal toggles "No HDMI signal".
WebRTC (two-way audio) is not faked.
"""
import asyncio
import os
import struct
import subprocess
import tempfile
import time

from aiohttp import WSMsgType, web

TOKEN = "fake-token"
state = {"nosignal": False}


def encode(codec: str) -> list[tuple[bool, bytes]]:
    """Encodes a 10 s test pattern and splits it into access units at the AUDs."""
    out = os.path.join(tempfile.gettempdir(), f"fake_kvm.{codec}")
    if not os.path.exists(out):
        enc = ["-c:v", "libx265", "-x265-params", "aud=1:keyint=30:bframes=0:log-level=error"] if codec == "h265" else \
              ["-c:v", "libx264", "-x264-params", "aud=1:keyint=30:bframes=0", "-profile:v", "baseline"]
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                        "testsrc2=size=960x720:rate=30,pad=1280:720:160:0:black", "-t", "10",
                        "-pix_fmt", "yuv420p", *enc, "-f", codec.replace("h265", "hevc"), out], check=True)
    data = open(out, "rb").read()
    hevc = codec == "h265"
    aud = 35 if hevc else 9
    starts, i = [], 0
    while (i := data.find(b"\x00\x00\x01", i)) >= 0:
        t = (data[i + 3] >> 1) & 0x3F if hevc else data[i + 3] & 0x1F
        if t == aud:
            starts.append(i - 1 if i > 0 and data[i - 1] == 0 else i)
        i += 3
    aus = []
    for a, b in zip(starts, starts[1:] + [len(data)]):
        au = data[a:b]
        types = []
        j = 0
        while (j := au.find(b"\x00\x00\x01", j)) >= 0:
            types.append((au[j + 3] >> 1) & 0x3F if hevc else au[j + 3] & 0x1F)
            j += 3
        key = any(t in (19, 20, 21) for t in types) if hevc else 5 in types
        aus.append((key, au))
    return aus


STREAMS = {}


def authed(req: web.Request) -> bool:
    return req.cookies.get("nano-kvm-token") == TOKEN


async def index(_):
    return web.Response(text="<html>fake nanokvm</html>", content_type="text/html")


async def info(req):
    if not authed(req):
        return web.json_response("unauthorized", status=401)
    return web.json_response({"code": 0, "msg": "success", "data": {"application": "fake"}})


async def login(req):
    if not req.headers.get("Origin"):
        return web.json_response({"code": -1, "msg": "csrf validation failed"}, status=403)
    body = await req.json()
    if body.get("password") != "admin":
        return web.json_response({"code": -2, "msg": "invalid username, password, 2fa code or recovery code"})
    resp = web.json_response({"code": 0, "msg": "success", "data": {"token": TOKEN}})
    resp.set_cookie("nano-kvm-token", TOKEN, path="/")
    return resp


async def ok(req):
    if not authed(req):
        return web.json_response("unauthorized", status=401)
    if req.method == "POST":
        print("POST", req.path, await req.text())
    return web.json_response({"code": 0, "msg": "success", "data": {"audioMode": "mic", "isMicEnabled": True}})


async def hid(req):
    if not authed(req):
        return web.json_response("unauthorized", status=401)
    ws = web.WebSocketResponse()
    await ws.prepare(req)
    last = 0
    async for msg in ws:
        if msg.type != WSMsgType.BINARY:
            continue
        d = msg.data
        if d[0] == 1:
            print(f"key   mods={d[1]:02x} keys={d[3:].hex()}")
        elif d[0] == 3 and len(d) == 20:
            seq, ms, buttons, x, y, wheel = struct.unpack("<IIBHHh", d[5:20])
            if buttons != last or wheel:
                last = buttons
                print(f"mouse seq={seq} buttons={buttons} x={x} y={y} wheel={wheel}")
    return ws


async def direct(req):
    if not authed(req):
        return web.json_response("unauthorized", status=401)
    codec = req.match_info["codec"]
    aus = STREAMS.setdefault(codec, encode(codec))
    ws = web.WebSocketResponse()
    await ws.prepare(req)
    print("video client", codec)
    sent = None
    t0 = time.monotonic()
    i = 0
    # like the firmware's ReadMessage loop: aiohttp only answers pings while something reads
    drain = asyncio.ensure_future(ws.receive())
    try:
        while not ws.closed:
            if drain.done():
                drain = asyncio.ensure_future(ws.receive())
            status = "-1" if state["nosignal"] else "1"
            if status != sent:
                await ws.send_str(f'{{"event":"video-status","data":"{status}"}}')
                sent = status
                i = 0  # restart at a keyframe after a change
            if not state["nosignal"]:
                key, au = aus[i % len(aus)]
                ts = int((time.monotonic() - t0) * 1e6)
                await ws.send_bytes(bytes([1 if key else 0]) + struct.pack("<Q", ts) + au)
                i += 1
            await asyncio.sleep(1 / 30)
    except ConnectionResetError:
        pass
    drain.cancel()
    return ws


async def toggle(_):
    state["nosignal"] = not state["nosignal"]
    return web.Response(text=f"nosignal={state['nosignal']}\n")


app = web.Application()
app.add_routes([
    web.get("/", index),
    web.get("/api/vm/info", info),
    web.post("/api/auth/login", login),
    web.get("/api/hid/pointer-mode", ok),
    web.post("/api/stream/mode", ok),
    web.get("/api/vm/device/virtual", ok),
    web.get("/api/ws", hid),
    web.get("/api/stream/{codec}/direct", direct),
    web.get("/fake/nosignal", toggle),
])

if __name__ == "__main__":
    web.run_app(app, port=8080)
