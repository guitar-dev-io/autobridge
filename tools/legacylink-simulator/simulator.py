#!/usr/bin/env python3
"""AutoBridge LegacyLink Simulator.

Stands in for a legacy car screen while the real LegacyLink code runs on an Android emulator or
phone (debug build). It creates the external display with Android's own "simulated secondary
display" setting, shows what AutoBridge draws on it, and sends touches as digitizer reports.

Standard library only. Needs `adb`. The page is served on 127.0.0.1 and nothing else.
"""
import argparse
import base64
import json
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import hid_backends

HERE = Path(__file__).resolve().parent
FINGERS = 5
HID_MAX = 32767


def digitizer_report(contacts):
    """The same bytes as dev.autobridge.input.UhidTouchReport, without the UHID header.

    contacts: [{"id": int, "x": 0..1, "y": 0..1, "down": bool}]
    """
    sent = contacts[:FINGERS]
    body = bytearray(FINGERS * 6 + 1)
    for slot, c in enumerate(sent):
        x = round(min(max(float(c["x"]), 0.0), 1.0) * HID_MAX)
        y = round(min(max(float(c["y"]), 0.0), 1.0) * HID_MAX)
        struct.pack_into("<BBHH", body, slot * 6, 1 if c.get("down", True) else 0, int(c["id"]) & 0x7F, x, y)
    body[-1] = len(sent)
    return body.hex()


def overlay_spec(width, height, dpi):
    width, height, dpi = int(width), int(height), int(dpi)
    if not (240 <= width <= 4096 and 240 <= height <= 4096 and 80 <= dpi <= 640):
        raise ValueError("display must be 240..4096 px a side and 80..640 dpi")
    return f"{width}x{height}/{dpi}"


class Device:
    def __init__(self, adb, serial, package, backend=None):
        self.adb, self.serial, self.package = adb, serial, package
        self.lock = threading.Lock()
        self.sock = None
        self.reader = None
        self.port = None
        self.backend = backend or hid_backends.MockBackend(self.deliver)

    def deliver(self, report):
        return self.request({"t": "hid", "report": report})

    def run(self, *args, check=True):
        cmd = [self.adb] + (["-s", self.serial] if self.serial else []) + list(args)
        done = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
        if check and done.returncode != 0:
            raise RuntimeError(done.stderr.strip() or f"adb {args[0]} failed")
        return done.stdout.strip()

    def _open(self):
        if self.port is None:
            self.port = int(self.run("forward", "tcp:0", f"localabstract:{self.package}.legacylink"))
        sock = socket.create_connection(("127.0.0.1", self.port), timeout=10)
        self.sock, self.reader = sock, sock.makefile("r", encoding="utf-8")

    def close(self):
        if self.sock:
            self.sock.close()
        self.sock = self.reader = None

    def request(self, message):
        """One request line, one reply line; reconnects once if the app was restarted."""
        with self.lock:
            for attempt in (1, 2):
                try:
                    if self.sock is None:
                        self._open()
                    self.sock.sendall((json.dumps(message) + "\n").encode())
                    line = self.reader.readline()
                    if not line:
                        raise ConnectionError("no answer")
                    return json.loads(line)
                except (OSError, ValueError) as error:
                    self.close()
                    # An adb restart drops the forward while this process keeps its port.
                    self.drop_forward()
                    if attempt == 2:
                        raise RuntimeError(
                            f"cannot reach AutoBridge ({error}). Is a debug build running on the device?"
                        ) from error

    def drop_forward(self):
        if self.port is not None:
            self.run("forward", "--remove", f"tcp:{self.port}", check=False)
            self.port = None

    def shutdown(self):
        self.backend.close()
        self.close()
        self.drop_forward()

    # -- what the page asks for -------------------------------------------------------------

    def command(self, body):
        action = body.get("action")
        if action == "launch":
            self.run("shell", "monkey", "-p", self.package, "-c", "android.intent.category.LAUNCHER", "1")
            return {"ok": True}
        if action == "display":
            spec = overlay_spec(body["width"], body["height"], body["dpi"])
            self.run("shell", "settings", "put", "global", "overlay_display_devices", spec)
            return {"ok": True, "display": spec}
        if action == "unplug":
            self.run("shell", "settings", "delete", "global", "overlay_display_devices")
            return {"ok": True}
        if action == "logs":
            text = self.run("logcat", "-d", "-t", "400", check=False)
            lines = [l for l in text.splitlines() if "LEGACYLINK" in l or "AndroidRuntime" in l]
            return {"lines": lines[-100:]}
        if action == "touch":
            report = digitizer_report(body["contacts"])
            started = time.monotonic()
            reply = self.backend.send(report)
            reply["roundTripMs"] = (time.monotonic() - started) * 1000
            reply["report"] = report
            return reply
        if action == "hid":
            if "cmd" in body:
                return self.backend.command(body["cmd"], address=str(body.get("address", "")))
            return self.backend.status()
        if action == "app":
            return self.request(body["request"])
        raise ValueError(f"unknown action {action!r}")


def make_handler(device, token, port):
    allowed_hosts = {f"127.0.0.1:{port}", f"localhost:{port}"}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def reply(self, code, content_type, data):
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if self.headers.get("Host") not in allowed_hosts or self.path.split("?")[0] != "/":
                return self.reply(404, "text/plain", b"not found")
            self.reply(200, "text/html; charset=utf-8", (HERE / "index.html").read_bytes())

        def do_POST(self):
            # The custom header forces a CORS preflight this server never answers, and the Host
            # check stops DNS rebinding: only the page opened from the printed URL can call this.
            if (self.headers.get("Host") not in allowed_hosts
                    or not secrets.compare_digest(self.headers.get("X-Token", ""), token)):
                return self.reply(403, "text/plain", b"forbidden")
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 65536:
                    raise ValueError("bad length")
                result = device.command(json.loads(self.rfile.read(length)))
                code = 200
            except (ValueError, KeyError, TypeError, RuntimeError, subprocess.TimeoutExpired) as error:
                result, code = {"error": str(error)}, 400
            self.reply(code, "application/json", json.dumps(result).encode())

    return Handler


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", help="adb device serial, when several are attached")
    parser.add_argument("--package", default="dev.autobridge", help="dev.autobridge.debug for a side-by-side build")
    parser.add_argument("--adb", default=shutil.which("adb") or str(Path.home() / "Library/Android/sdk/platform-tools/adb"))
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--no-browser", action="store_true")
    parser.add_argument("--hid", choices=("mock", "classic", "ble"), default="mock",
                        help="where touches go: recorded and passed over ADB (mock), or real Bluetooth (macOS)")
    parser.add_argument("--hid-helper", default=str(hid_backends.DEFAULT_HELPER), help=argparse.SUPPRESS)
    parser.add_argument("--screenshot", metavar="FILE", help="save what is on the legacy display as PNG and exit")
    args = parser.parse_args(argv)

    real = args.hid != "mock"
    if not Path(args.adb).exists() and not shutil.which(args.adb):
        # Real Bluetooth needs no ADB; the preview and the device controls then stay empty.
        if not real or args.screenshot:
            sys.exit("adb not found. Install Android platform-tools or pass --adb /path/to/adb")
        print("adb not found: Bluetooth input only, no preview")
    backend = None
    if real and not args.screenshot:
        if sys.platform != "darwin" or not Path(args.hid_helper).exists():
            sys.exit("--hid classic|ble needs macOS and the helper. Build it with:\n"
                     "  swift build -c release --package-path tools/legacylink-simulator/hid-mac")
        backend = hid_backends.HelperBackend(args.hid, [args.hid_helper])
    device = Device(args.adb, args.serial, args.package, backend)

    if args.screenshot:
        try:
            shot = device.request({"t": "frame", "png": True})
            if "image" not in shot:
                sys.exit(shot.get("error", "no picture"))
            Path(args.screenshot).write_bytes(base64.b64decode(shot["image"]))
            print(f"{args.screenshot}: {shot['width']}x{shot['height']}")
        finally:
            device.shutdown()
        return

    token = secrets.token_urlsafe(24)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(device, token, args.port))
    url = f"http://127.0.0.1:{args.port}/#{token}"
    print(f"LegacyLink Simulator: {url}\nCtrl-C to stop.", flush=True)
    if not args.no_browser:
        webbrowser.open(url)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        device.shutdown()


if __name__ == "__main__":
    main()
