#!/usr/bin/env python3
"""Tests for the simulator host. Run: python3 tools/legacylink-simulator/test_simulator.py"""
import http.client
import json
import socket
import sys
import tempfile
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

import hid_backends
import simulator


class ReportTest(unittest.TestCase):
    def test_layout_matches_the_android_encoder(self):
        report = bytes.fromhex(simulator.digitizer_report([{"id": 3, "x": 1.0, "y": 0.0, "down": True}]))
        self.assertEqual(31, len(report))
        self.assertEqual(bytes([1, 3, 0xFF, 0x7F, 0, 0]), report[:6])
        self.assertEqual(1, report[-1])

    def test_positions_are_clamped_and_fingers_capped(self):
        many = [{"id": i, "x": -1, "y": 2} for i in range(9)]
        report = bytes.fromhex(simulator.digitizer_report(many))
        self.assertEqual(5, report[-1])
        self.assertEqual(bytes([0, 0, 0xFF, 0x7F]), report[2:6])

    def test_overlay_spec_refuses_nonsense(self):
        self.assertEqual("800x480/140", simulator.overlay_spec("800", 480, 140))
        for bad in [(10, 480, 140), (800, 480, 10000), ("800; reboot", 480, 140)]:
            with self.assertRaises(ValueError):
                simulator.overlay_spec(*bad)


FAKE_HELPER = """
import json, sys
def say(**event): print(json.dumps(event), flush=True)
say(event="state", state="connected", detail=sys.argv[1])
for line in sys.stdin:
    command = json.loads(line)
    if command["cmd"] == "quit": break
    with open(sys.argv[0] + ".log", "a") as log: log.write(line)
"""


class HidBackendTest(unittest.TestCase):
    def test_descriptor_is_the_five_finger_touch_screen(self):
        descriptor = bytes.fromhex(hid_backends.DESCRIPTOR_HEX)
        self.assertEqual(261, len(descriptor))
        self.assertEqual(bytes.fromhex("050d0904a101"), descriptor[:6])

    def test_mock_records_and_survives_a_missing_device(self):
        def deliver(report):
            raise RuntimeError("no device")

        mock = hid_backends.MockBackend(deliver)
        self.assertEqual({"delivered": False, "note": "no device"}, mock.send("00"))
        self.assertEqual(["00"], list(mock.reports))
        with self.assertRaises(ValueError):
            mock.command("connect")

    def test_helper_gets_reports_and_releases_the_fingers_on_close(self):
        with tempfile.TemporaryDirectory() as folder:
            script = Path(folder) / "fake.py"
            script.write_text(FAKE_HELPER)
            backend = hid_backends.HelperBackend("ble", [sys.executable, str(script)])
            deadline = time.monotonic() + 10
            while backend.status()["state"] != "connected" and time.monotonic() < deadline:
                time.sleep(0.02)
            self.assertEqual("ble", backend.status()["detail"])
            backend.send("ab")
            backend.close()
            sent = [json.loads(line)["hex"] for line in Path(f"{script}.log").read_text().splitlines()]
            self.assertEqual(["ab", hid_backends.RELEASE_ALL], sent)
            with self.assertRaises(RuntimeError):
                backend.send("ab")


class ForwardTest(unittest.TestCase):
    def test_forwards_again_after_adb_dropped_the_forward(self):
        listener = socket.create_server(("127.0.0.1", 0))
        self.addCleanup(listener.close)

        def answer():
            connection, _ = listener.accept()
            with connection, connection.makefile("r") as reader:
                reader.readline()
                connection.sendall(b'{"ok": true}\n')

        threading.Thread(target=answer, daemon=True).start()
        device = simulator.Device("adb", None, "pkg")
        device.run = lambda *args, **kwargs: str(listener.getsockname()[1])
        with socket.create_server(("127.0.0.1", 0)) as gone:
            device.port = gone.getsockname()[1]
        self.assertEqual({"ok": True}, device.request({"t": "state"}))
        device.close()


class ServerTest(unittest.TestCase):
    def setUp(self):
        class Fake:
            def command(self, body):
                return {"echo": body}

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), None)
        self.port = self.server.server_address[1]
        self.server.RequestHandlerClass = simulator.make_handler(Fake(), "secret", self.port)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def post(self, headers):
        connection = http.client.HTTPConnection("127.0.0.1", self.port)
        connection.request("POST", "/", json.dumps({"action": "x"}), headers)
        return connection.getresponse().status

    def test_needs_the_token_and_a_local_host_name(self):
        self.assertEqual(200, self.post({"X-Token": "secret"}))
        self.assertEqual(403, self.post({}))
        self.assertEqual(403, self.post({"X-Token": "wrong"}))
        self.assertEqual(403, self.post({"X-Token": "secret", "Host": "evil.example"}))


if __name__ == "__main__":
    unittest.main()
