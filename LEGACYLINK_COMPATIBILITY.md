# LegacyLink compatibility

**No head unit or car has been verified.** Nothing below is a support claim.

Seen so far (2026-12-28): the picture on a simulated display of a Xiaomi 12 (Android 15), and one
user report of a Samsung phone showing it on a car screen, models not recorded. There DeX started
first with AutoBridge over it, and the sound stayed on the phone. AutoBridge now asks DeX for full
screen and sends its own player's sound to the screen; neither has been tried on a Samsung yet. Web
pages cannot choose an output, so their sound follows the phone's setting.

## Hardware matrix

| Combination | State |
|---|---|
| Phone with USB-C DisplayPort Alt Mode → USB-C/HDMI adapter → HDMI input | Pending hardware test |
| Phone without video output on USB-C | Unsupported (Android reports no display) |
| Miracast receiver ("cast screen") | Experimental, pending |
| Android head unit's second display | Pending |
| Honda with Panasonic SmartAppCar, any model or year | Pending, research only |
| Honda BR-V, any year | Pending, not tested |
| Bluetooth HID touch screen (HID device; phone is host) | Experimental, pending |
| USB HID touch screen | Experimental, pending |
| BLE HID (HOGP) | Experimental, pending |

## Phone side

- **Video output** needs hardware: DisplayPort Alt Mode on USB-C (many mid-range and budget phones do
  not have it). No public API reports the capability; the only test is to plug in a screen.
- A phone sending HDMI over its only USB-C port cannot also run wired Android Auto, and may need a
  hub with power delivery to charge at the same time.
- Android 10+ (`minSdk 29`).

## Honda SmartAppCar research

References:
[Panasonic SmartAppCar](https://microsite.panasonic.co.th/smartphone/honda/),
[Android guide](https://microsite.panasonic.co.th/smartphone/honda/2WH/android/en/about.html),
[Android input routing](https://source.android.com/docs/core/display/multi_display/input-routing).

**Not done:** the two Panasonic pages were not examined in this work, so nothing about SmartAppCar's
protocol, video path or touch profile is asserted here. Do not assume one head unit behaves like
another. The `HONDA_LEGACY` profile's 800×480 is a starting assumption to be corrected on hardware.

Questions a test on the real unit has to answer:

1. Does it accept a plain HDMI signal from a phone, on which input, at what resolution?
2. Does it lock the HDMI input while moving? (Leave that lock alone.)
3. Does it appear to Android as a Bluetooth HID device at all, or does it need the vendor app's own
   protocol? If the latter, touch is **unsupported** by LegacyLink.
4. If HID: digitizer or mouse, absolute or relative, how many contacts, which buttons?
5. Does Android deliver those events to the phone's display or to the external one?

## Android input facts the design rests on

- Android supports HID host for Bluetooth Classic and HOGP; apps receive standard `MotionEvent` and
  `KeyEvent`, never raw reports.
- Binding an input device to a display is done by the platform (port or unique-id association in
  system configuration); an ordinary app cannot set it.
- `BluetoothHidDevice` makes the phone act as a keyboard or mouse for something else: the opposite
  direction, so not used.

## Hardware validation checklist

Record phone model, Android version, adapter, head unit model and year for each run. Parked, with
the parking brake on.

- [ ] Plug in: status shows **Display detected**, then the home appears (or the notification does)
- [ ] Picture fills the panel; note any cropped edge → set the margin
- [ ] Reported resolution and refresh rate in Diagnostics match the panel
- [ ] Each picture size: text legible, nothing cut off, Thai renders
- [ ] Unplug and replug five times: reconnects, no crash, no window left on the phone
- [ ] Lock the phone; rotate the phone; take a call
- [ ] Audio comes from the car speakers (HDMI or Bluetooth)
- [ ] Pair HID: the device is listed under Touch input, with its kind
- [ ] Start touch: tap, long press, swipe, drag land where touched
- [ ] Calibration: three crosses, then re-check corners
- [ ] Multi-touch (if the panel reports it); Back key (if it sends one)
- [ ] Bluetooth off/on: input returns without restarting the app
- [ ] 60 minutes: temperature, battery drain, memory in Diagnostics stay steady
- [ ] Disable LegacyLink: Android Auto works as before, wired and wireless
