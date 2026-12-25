#!/usr/bin/env python3
"""Experiment B probe: send AOA 2.0 HID input from a PC (the USB host) to a connected phone.

Needs no Developer options or USB debugging on the phone. Needs pyusb and libusb on the PC
(`pip install pyusb`); Linux may need sudo. Only one USB host can hold the phone, so test Multi-app
over wireless Android Auto, with this PC on the cable. Run it while the car is parked.

  aoa_hid_probe.py --list
  aoa_hid_probe.py --device 18d1:4ee1 --width 1080 --height 2400 tap 540 1200
  aoa_hid_probe.py --device 18d1:4ee1 back

Expected (see docs/DUOSCREEN_INPUT.md): input lands on the phone's own screen, not in a pane.
"""
import argparse
import sys
import time

GET_PROTOCOL, REGISTER_HID, UNREGISTER_HID, SET_HID_REPORT_DESC, SEND_HID_EVENT = 51, 54, 55, 56, 57
VENDOR_IN, VENDOR_OUT = 0xC0, 0x40

# One finger of the digitizer: tip switch, padding, contact id, X, Y (the app's UhidTouchReport).
FINGER = bytes.fromhex("050d0922a102094215002501750195018102950781030951257f75089501810205 0126ff7f751009308102 09318102c0")
FINGERS = 5
TOUCH = bytes.fromhex("050d0904a101") + FINGER * FINGERS + bytes.fromhex("050d0954150025057508950181 02c0")
CONSUMER = bytes.fromhex("050c0901a101150026ff0319002aff03751095018100c0")
CONSUMER_HOME, CONSUMER_BACK = 0x223, 0x224
TOUCH_ID, CONSUMER_ID = 1, 2


def touch_report(down, x, y, width, height):
    report = bytearray(FINGERS * 6 + 1)
    report[0] = 1 if down else 0
    for at, value, size in ((2, x, width), (4, y, height)):
        scaled = round(min(max(value / max(size - 1, 1), 0.0), 1.0) * 32767)
        report[at:at + 2] = scaled.to_bytes(2, "little")
    report[-1] = 1
    return bytes(report)


def register(device, hid_id, descriptor):
    device.ctrl_transfer(VENDOR_OUT, REGISTER_HID, hid_id, len(descriptor), None)
    for offset in range(0, len(descriptor), 64):
        device.ctrl_transfer(VENDOR_OUT, SET_HID_REPORT_DESC, hid_id, offset, descriptor[offset:offset + 64])


def send(device, hid_id, report):
    device.ctrl_transfer(VENDOR_OUT, SEND_HID_EVENT, hid_id, 0, report)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--list", action="store_true", help="list USB devices")
    parser.add_argument("--device", help="vendor:product in hex")
    parser.add_argument("--width", type=int, help="phone screen width in pixels, as it is held")
    parser.add_argument("--height", type=int)
    parser.add_argument("action", nargs="?", choices=["tap", "swipe", "back", "home"])
    parser.add_argument("points", nargs="*", type=int, help="tap: x y; swipe: x1 y1 x2 y2 (portrait)")
    args = parser.parse_args()

    wanted = {"tap": 2, "swipe": 4, "back": 0, "home": 0}
    if not args.list:
        if not args.device or not args.action or len(args.points) != wanted[args.action]:
            parser.error("give --device, an action and its coordinates")
        if wanted[args.action] and not (args.width and args.height):
            parser.error("tap and swipe need --width and --height")

    import usb.core  # imported late so --help works without pyusb

    def version(device):
        try:
            return int.from_bytes(bytes(device.ctrl_transfer(VENDOR_IN, GET_PROTOCOL, 0, 0, 2)), "little")
        except usb.core.USBError:
            return 0

    if args.list:
        # Not probed for AOA: that would send a vendor request to every device on the bus.
        for device in usb.core.find(find_all=True):
            print(f"{device.idVendor:04x}:{device.idProduct:04x}")
        return 0

    vendor, product = (int(part, 16) for part in args.device.split(":"))
    device = usb.core.find(idVendor=vendor, idProduct=product)
    if device is None:
        print("device not found", file=sys.stderr)
        return 1
    aoa = version(device)
    print(f"AOA protocol version: {aoa}")
    if aoa < 2:
        print("Unsupported: HID needs AOA 2", file=sys.stderr)
        return 1

    hid_id = CONSUMER_ID if args.action in ("back", "home") else TOUCH_ID
    register(device, hid_id, CONSUMER if hid_id == CONSUMER_ID else TOUCH)
    try:
        time.sleep(1.2)  # Android needs a moment to take up a new input device.
        if hid_id == CONSUMER_ID:
            send(device, hid_id, (CONSUMER_BACK if args.action == "back" else CONSUMER_HOME).to_bytes(2, "little"))
            send(device, hid_id, bytes(2))
        else:
            x1, y1 = args.points[:2]
            x2, y2 = args.points[-2:]
            for step in range(21):
                x, y = x1 + (x2 - x1) * step / 20, y1 + (y2 - y1) * step / 20
                send(device, hid_id, touch_report(True, x, y, args.width, args.height))
                time.sleep(0.01)
            send(device, hid_id, touch_report(False, x2, y2, args.width, args.height))
        print("sent")
    finally:
        device.ctrl_transfer(VENDOR_OUT, UNREGISTER_HID, hid_id, 0, None)
    return 0


if __name__ == "__main__":
    sys.exit(main())
