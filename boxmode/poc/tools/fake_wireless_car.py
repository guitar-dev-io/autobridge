#!/usr/bin/env python3
"""The car's side of a wireless connection, for WirelessLinkTest.

Port 5290 stands in for the Bluetooth link and 5291 does the same with a wrong password. The address
they hand out leads to port 5288 here, which joins the phone to a desktop head unit that dials 5289.

  adb reverse tcp:5290 tcp:5290 && adb reverse tcp:5291 tcp:5291
  fake_wireless_car.py SSID PASSWORD BSSID [HOST_ADDRESS_AS_THE_PHONE_SEES_IT]

With the BSSID Android can skip its dialog once the app is approved, which a test can do with
"adb shell cmd wifi network-requests-set-user-approved dev.autobridge.boxmode.poc yes".
"""
import socket
import struct
import sys
import threading

SSID, PASSWORD, BSSID = sys.argv[1:4]
HOST = sys.argv[4] if len(sys.argv) > 4 else "10.0.2.2"


def varint(n):
    out = b""
    while n > 127:
        out += bytes([n & 127 | 128])
        n >>= 7
    return out + bytes([n])


def number(field, value):
    return varint(field << 3) + varint(value)


def text(field, value):
    return varint(field << 3 | 2) + varint(len(value)) + value.encode()


def setup(link, password):
    def send(kind, body=b""):
        link.sendall(struct.pack(">HH", len(body), kind) + body)

    def expect(kind):
        while True:
            size, got = struct.unpack(">HH", link.recv(4, socket.MSG_WAITALL))
            body = link.recv(size, socket.MSG_WAITALL) if size else b""
            if got == 8:
                send(9, body)
            else:
                print("phone: message", got, body.hex(), flush=True)
                if got == kind:
                    return
    try:
        send(4, number(1, 4) + number(2, 2))
        expect(5)
        send(1, text(1, HOST) + number(2, 5288))
        expect(2)
        send(3, text(1, SSID) + text(2, password) + text(3, BSSID) + number(4, 8))
        expect(6)
        while True:
            expect(-1)
    except (struct.error, OSError):
        print("setup link closed", flush=True)


def serve(port, handle):
    server = socket.create_server(("0.0.0.0", port))

    def loop():
        while True:
            link = server.accept()[0]
            threading.Thread(target=handle, args=(link,), daemon=True).start()
    threading.Thread(target=loop, daemon=True).start()


def pump(source, target):
    try:
        while data := source.recv(65536):
            target.sendall(data)
    except OSError:
        pass
    for end in (source, target):
        try:
            end.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


serve(5290, lambda link: setup(link, PASSWORD))
serve(5291, lambda link: setup(link, PASSWORD + "-wrong"))
phones = socket.create_server(("0.0.0.0", 5288))
head_units = socket.create_server(("127.0.0.1", 5289))
while True:
    phone = phones.accept()[0]
    print("phone connected over Wi-Fi", flush=True)
    head_unit = head_units.accept()[0]
    threading.Thread(target=pump, args=(phone, head_unit), daemon=True).start()
    threading.Thread(target=pump, args=(head_unit, phone), daemon=True).start()
