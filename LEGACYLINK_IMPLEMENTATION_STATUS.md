# LegacyLink: implementation status

States used: **Implemented** (code exists, unit-tested where it is pure), **Emulator verified**
(seen working on an Android 11 software emulator through the simulator), **Device verified** (real
phone), **Head unit verified**, **Experimental**, **Unsupported**, **Pending hardware test**.

**Nothing is Device verified or Head unit verified.**

| Capability | State | Notes |
|---|---|---|
| Display detection, connect, disconnect, unplug and replug | Emulator verified | With Android's overlay display, not HDMI |
| Home on the second display (800×480, 1280×720) | Emulator verified | Reuses the car home renderer |
| Opening a screen from a touch on that display | Emulator verified | Radio opened from an injected digitizer report |
| Back | Emulator verified | |
| Live theme and light/dark change | Emulator verified | One preset and mode checked visually (Titanium, light) |
| Side-by-side split with the media panel | Emulator verified | 70:30 |
| Other splits (50:50, 30:70, stacked), web panel | Implemented | |
| Display profiles, scaling, overscan, safe area | Implemented | Unit tests; not all seen on screen |
| Touch calibration | Implemented | Unit tests; needs an external pointer to run |
| External HID input bridge (`LegacyInputActivity`) | Experimental | No external input device has been tried |
| Settings page | Emulator verified | Renders and reports "No display detected" truthfully |
| DuoScreen on the legacy display (`lab`, `personal`) | Implemented | Needs Shizuku or root, as DuoScreen already does |
| Host simulator (web UI, ADB transport, debug builds) | Emulator verified | Run on Linux; macOS not tried |
| Simulator mock HID backend | Implemented | Unit tests |
| Simulator Bluetooth Classic HID backend (macOS) | Experimental, pending hardware test | Never run |
| Simulator BLE HID backend (macOS) | Experimental, pending hardware test | Never run |
| HDMI output from a real phone | Pending hardware test | |
| Wireless display (Miracast) | Experimental, pending hardware test | |
| Honda SmartAppCar protocol | Unsupported | Not researched against the vendor pages; nothing is emulated |
| Android Auto wired and wireless | Unchanged | The host chooses the transport; not retested on a device |

## Fixed on the way

`AppLocale` threw a `NullPointerException` while `AutoBridgeApplication` attached its base context
(`applicationContext` is null at that point), so the app crashed on launch on an Android 11 emulator.
The code path is taken below Android 13 (API 29–32) and predates LegacyLink. Not reproduced on a
physical phone.

## Known limitations

- Android sends an external touch screen or mouse to a display by its own rules; an ordinary app
  cannot choose. The bridge only works while its screen is in front on the phone.
- Only AutoBridge's own screens can be driven. Home and system gestures stay with the phone.
- No public API says whether a phone has USB-C video output; plugging in a screen is the only test.
- Audio routing to the HDMI sink is decided by Android.
- Frame rate, CPU, memory, battery and heat have not been measured meaningfully (the emulator has no
  hardware acceleration).
