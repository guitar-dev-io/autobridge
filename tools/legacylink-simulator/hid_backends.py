"""Where the simulator's touch reports go: a mock for tests, or a real Bluetooth HID link.

The real links are a small macOS program (hid-mac/) that makes the Mac look like a touch screen to
the phone. It speaks JSON lines: commands on its stdin, events on its stdout.
"""
import json
import subprocess
import threading
import time
from collections import deque
from pathlib import Path

HERE = Path(__file__).resolve().parent
DEFAULT_HELPER = HERE / "hid-mac/.build/release/legacylink-hid"

# The same bytes as UhidTouchReport.descriptor() in the app: a five-finger touch screen, no report
# id. test_simulator.py and LegacyInputTest hold both sides to this one string.
_FINGER = (
    "050d0922a102" "09421500250175019501 8102" "95078103" "0951257f750895018102"
    "050126ff7f7510" "09308102" "09318102" "c0"
).replace(" ", "")
DESCRIPTOR_HEX = "050d0904a101" + _FINGER * 5 + "050d095415002505750895018102c0"

RELEASE_ALL = "00" * 31


class MockBackend:
    """Records every report. With `deliver`, also hands it to the app (over ADB) if one answers."""

    name = "mock"

    def __init__(self, deliver=None):
        self.deliver = deliver
        self.reports = deque(maxlen=1000)

    def status(self):
        return {"backend": self.name, "state": "ready", "detail": "", "sent": len(self.reports)}

    def send(self, report):
        self.reports.append(report)
        if self.deliver is None:
            return {"delivered": False}
        try:
            return {"delivered": True, **self.deliver(report)}
        except RuntimeError as error:
            return {"delivered": False, "note": str(error)}

    def command(self, cmd, **_):
        raise ValueError("the mock backend has no Bluetooth to " + cmd)

    def close(self):
        pass


class HelperBackend:
    """Bluetooth Classic ("classic") or BLE ("ble") through the macOS helper."""

    def __init__(self, transport, command):
        """[command] is the argv that starts the helper, without the transport and descriptor."""
        self.name = transport
        self.lock = threading.Lock()
        self.state = {"state": "starting", "detail": ""}
        self.devices = []
        self.sent = 0
        try:
            self.process = subprocess.Popen(
                list(command) + [transport, DESCRIPTOR_HEX],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
        except OSError as error:
            raise RuntimeError(f"cannot start the Bluetooth helper: {error}") from error
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        for line in self.process.stdout:
            try:
                event = json.loads(line)
                kind = event["event"]
            except (ValueError, KeyError, TypeError):
                continue
            if kind == "state":
                self.state = {"state": str(event.get("state")), "detail": str(event.get("detail", ""))}
                print(f"bluetooth: {self.state['state']} {self.state['detail']}".rstrip(), flush=True)
            elif kind == "devices":
                self.devices = event.get("devices", [])
        code = self.process.wait()
        if self.state["state"] != "error":
            self.state = {"state": "stopped", "detail": f"the helper exited with {code}"}

    def status(self):
        return {"backend": self.name, "sent": self.sent, "devices": self.devices, **self.state}

    def _write(self, message):
        with self.lock:
            if self.process.poll() is not None:
                raise RuntimeError(f"the Bluetooth helper is not running ({self.state['detail']})")
            try:
                self.process.stdin.write(json.dumps(message) + "\n")
                self.process.stdin.flush()
            except OSError as error:
                raise RuntimeError(f"the Bluetooth helper stopped: {error}") from error

    def send(self, report):
        if self.state["state"] != "connected":
            raise RuntimeError(f"no Bluetooth host is connected ({self.state['state']})")
        self._write({"cmd": "report", "hex": report})
        self.sent += 1
        return {"delivered": True}

    def command(self, cmd, address=""):
        if cmd not in ("devices", "connect", "disconnect"):
            raise ValueError(f"unknown Bluetooth command {cmd!r}")
        self._write({"cmd": cmd, "address": address})
        return self.status()

    def close(self):
        if self.process.poll() is None:
            try:
                # A finger left down on the phone would stay down.
                if self.state["state"] == "connected":
                    self._write({"cmd": "report", "hex": RELEASE_ALL})
                    time.sleep(0.1)
                self._write({"cmd": "quit"})
                self.process.wait(timeout=5)
            except (RuntimeError, subprocess.TimeoutExpired):
                self.process.kill()
                self.process.wait()
        self.reader.join(timeout=2)
