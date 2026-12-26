# LegacyLink: test report

Run in a Linux cloud container. No phone, head unit, Mac or HDMI screen was available.

## Build and unit tests

| Check | Result |
|---|---|
| `testSafeDebugUnitTest` | 1628 tests, 0 failures |
| `testPersonalDebugUnitTest` | 1665 tests, 0 failures |
| `testLabDebugUnitTest` | 1628 tests, 0 failures |
| `assembleSafeDebug`, `assemblePersonalDebug`, `assembleLabDebug` | built |
| `assemblePersonalRelease` (R8) | built |
| `lintSafeDebug` | passed |
| `scripts/check-i18n.sh`, `check-play-manifest.sh`, `check-car-entries.py` | passed |
| `tools/legacylink-simulator/test_simulator.py` | 8 tests, passed |

The three unit test rows were run again on the final code only for `personal`'s LegacyLink tests
(one test was added to check the simulator's HID descriptor against the app's).

22 of the unit tests are new and cover profiles, viewport and overscan, calibration, contact
tracking, digitizer report decoding, pane splitting and the connection rules.

## Emulator run

Android 11 (API 30) x86_64, software emulation. The APK was the `personal` debug build with its
native libraries removed and re-signed, because the image cannot run ARM code; anything that needs
those libraries (offline voice) was therefore not exercised. The second screen was
`overlay_display_devices`; touches were digitizer reports sent through the debug-only simulator
socket, which calls the input bridge directly and does not pass through Android's input stack.

| Step | Result |
|---|---|
| App launch | crashed (NPE in `AppLocale`), fixed, then launched |
| Connect 800×480, Home drawn | passed |
| Tap "Radio" | opened the Radio screen (station list failed to load: no DNS in the emulator) |
| Back | returned to Home |
| Theme Titanium, light | redrawn |
| Split 70:30 with media panel | passed |
| Disconnect, connect, unplug, replug at 1280×720 | passed |
| Settings page | rendered |

Android reported "not responding" for this app and for System UI several times; the trace read for
one of the app's showed an idle main thread. They are attributed to the speed of software emulation,
which has not been confirmed on hardware.

## Bluetooth HID backends

Not run. There is no Mac or Bluetooth radio in the test environment. The macOS helper compiled and
the host tests passed on a GitHub `macos-15-intel` runner (`LegacyLink simulator` workflow);
compiling is all that shows. To verify on hardware, for each of
`classic` and `ble`: pairing, the status reaching *connected*, a tap, a swipe, two fingers, which
display Android uses, reconnect after the phone's Bluetooth is turned off and on, and no finger left
down after the simulator quits.

## Regression

Android Auto projection (wired and wireless), the Desktop Head Unit, DuoScreen with Shizuku and
Rear screen were **not** run. The changes to existing code are: one hook in the application class,
one settings link, three manifest entries, moving the car home's "continue" item into a shared
function, and the `AppLocale` null check.
