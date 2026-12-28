# AutoBridge LegacyLink Simulator (macOS)

A desktop page that stands in for a legacy car screen. The LegacyLink code under test is the real
one, running on an Android Emulator or a phone; the simulator creates the display, shows what is
drawn on it and sends touches as digitizer reports. It also runs on Linux.

```
browser ── 127.0.0.1 ── simulator.py ── adb ──┬─ settings: overlay_display_devices  (display on/off)
                                              └─ forwarded Unix socket ── debug build (frames, HID, state)
```

adb is a test tool here only. LegacyLink itself never needs adb or Developer options.

## Install

1. Python 3.9+ (`python3 --version`; `xcode-select --install` provides one).
2. Android platform-tools: `brew install --cask android-platform-tools`, or Android Studio's SDK.
3. An emulator from Android Studio's Device Manager (API 29+), or a phone with USB debugging.
4. A **debug** build of AutoBridge on it:

```bash
./gradlew installPersonalDebug
```

The app's native libraries are built for ARM only. An Apple-silicon Mac's arm64 emulator images
run it as is.

## Run

```bash
python3 tools/legacylink-simulator/simulator.py
```

It opens `http://127.0.0.1:8765/#<token>`. Options: `--serial <id>`, `--package
dev.autobridge.debug`, `--adb /path/to/adb`, `--port`, `--no-browser`, and
`--screenshot out.png` (save the legacy display and exit).

Then: **Open AutoBridge** → pick a size → **Connect display**.

## Real Bluetooth HID (experimental, not yet tried on hardware)

`--hid` chooses where touches on the preview go.

| Backend | Path | Use |
|---|---|---|
| `mock` (default) | recorded, and handed to the app over adb if one answers | automated tests, emulator |
| `classic` | Mac → phone, Bluetooth Classic HID | what older car screens use |
| `ble` | Mac → phone, HID over GATT | newer hosts |

With `classic` or `ble` the Mac presents itself to the phone as a five-finger touch screen, and the
phone's own Bluetooth and input stacks handle it. adb, if present, is still used for the preview and
the display, never for touches. No Mac administrator rights or phone Developer options are needed
for the input itself.

Build the helper once (macOS 13+, Xcode command line tools):

```bash
swift build -c release --package-path tools/legacylink-simulator/hid-mac
```

The terminal needs Bluetooth permission (System Settings → Privacy & Security → Bluetooth).

**Classic**

```bash
python3 tools/legacylink-simulator/simulator.py --hid classic
```

1. Start the simulator first, so the phone finds the HID record when it pairs.
2. Pair the phone and the Mac. If they were already paired, remove the pairing on both and pair again.
3. In the page: Touch output → List paired → choose the phone → Connect.

**BLE**

```bash
python3 tools/legacylink-simulator/simulator.py --hid ble
```

Pair "LegacyLink Touch" (or the Mac's name) from the phone's Bluetooth settings. The status changes
to *connected* when the phone subscribes.

**On the phone:** open LegacyLink settings → Touch → Start touch (shown once the device is paired) and leave that screen in front, then
touch the preview. Record which display Android sends the touches to; that is its decision.

Without a car screen, a second display can be the overlay display (needs adb) or a USB-C/HDMI
monitor. This tests Bluetooth HID between a Mac and a phone. It does not test HDMI output, a head
unit's own Bluetooth behaviour or any Honda-specific protocol.

The design follows what [darwin-bt-remote](https://github.com/jqssun/darwin-bt-remote) (AGPL-3.0)
documents about macOS's limits; no code from it is included.

## What it can do

| Need | How |
|---|---|
| Custom resolution, density | Size / Width / Height / Density, then Connect display |
| Head unit profiles, scaling, overscan, split | LegacyLink group |
| Connect / disconnect | Connect display / Disconnect |
| Orientation change | Change orientation (swaps width and height) |
| Mouse to touch, tap, swipe, drag | On the preview |
| Simulated multi-touch | Hold Shift: a second contact mirrored through the centre |
| Mock HID reports, input inspector | Log pane: each down/up with the report bytes; app events |
| Frame rate, latency, CPU, memory | Status line (app fps and draw time, preview fps, input round trip) |
| Screenshot | Save screenshot, or `--screenshot` |
| Debug log | Show app log |
| Theme preview | Theme group (writes the app's appearance setting) |
| DuoScreen preview | LegacyLink split from the page; Duo Screen from the phone's LegacyLink settings, More options |

## What it does not prove

- Not a head unit: no HDMI signalling, overscan or EDID.
- With the `mock` backend, touches enter at `LegacyInput`, after Android's input stack. Calibration,
  gesture tracking and view dispatch are exercised; Android's handling of a real HID device is not.
  That needs `classic` or `ble`.
- The overlay display is not a plugged-in monitor; hot-plug behaviour can differ.

## Other ways to get a second display

- **Emulator secondary display**: Extended controls → Displays → Add secondary display.
- **Developer options** → Simulate secondary displays.
- **scrcpy** 3.x, for trying apps on a virtual display: `scrcpy --new-display=800x480/140`. That
  display is private to scrcpy, so LegacyLink's automatic selection will not take it.

## Security

The page is served on 127.0.0.1, needs the token from the printed URL and checks the Host header.
The app side is a Unix socket only the adb shell can use, present only in debug builds.

## Host tests

```bash
python3 tools/legacylink-simulator/test_simulator.py
```
