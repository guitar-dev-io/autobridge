# Box Mode (research)

AutoBridge drawing its own car screen and projecting it to the head unit itself, instead of being an
app inside Google's Android Auto. The phone needs no Developer Options, ADB, Shizuku or root for it.

**Status: isolated proof of concept. Not part of AutoBridge, and not ready to be.** It works against
an open-source head unit and is refused by Google's own. See [Blockers](#blockers).

| Module | What it is |
|---|---|
| `:boxmode:core` | Plain Kotlin/JVM: wire format, TLS, session, capabilities, reconnect policy, safety gate, layout, touch routing, wireless setup |
| `:boxmode:poc` | A separate app (`dev.autobridge.boxmode.poc`): virtual display, encoder, panes, USB, wireless and TCP links |

Neither is in the default build. `settings.gradle.kts` includes them only with
`-Pautobridge.boxMode=true`, and `:app` does not depend on them.

## How it works

```
BoxRootView (panes)  ->  Presentation on a private VirtualDisplay  ->  MediaCodec H.264
                                                                          |
car touch  ->  BoxTouchRouter  ->  the pane's own views          ProjectionSession  ->  USB accessory or TCP
```

- The display only ever shows this app's windows, so there is no screen capture and no consent dialog.
- Touches go straight into this app's views. Nothing is injected into Android or into other apps.
- Nothing is sent unless the car has given projection the video focus. When it takes the screen back,
  as for its reversing camera, the display and encoder are torn down; they are rebuilt when it returns it.
- Parked-only panes need the head unit to say "unrestricted" *and* no speed, gear or brake signal to
  disagree (`BoxSafetyGate`). No answer counts as driving. There is no bypass, and nothing is taken
  from the app's `SafetyEnforcement`, which reports without blocking.
- Video modes, touch panel, audio format and sensors come from the head unit's own description.
  Nothing is decided by car model.
- The user approves each head unit once, by its certificate fingerprint.

Wireless starts over Bluetooth, as cars expect: the head unit names its Wi-Fi network and address
(`WirelessSetup`), the phone joins with Android's own per-app network request, and the session runs
over that. Android asks the user to allow the network the first time. The extra permission is "nearby
devices" on Android 12 and later; location is not needed. Open networks are refused.

Reused from AutoBridge: Duo Screen's pane geometry (compiled from its one source) and the theme
engine's `CarLook` from `:common`, with Shizuku excluded.

## Run it

```bash
./gradlew -Pautobridge.boxMode=true :boxmode:core:test :boxmode:poc:assembleDebug
```

Install the APK, tap **Wait for a head unit**, and point a head unit that accepts self-signed phones
at port 5277. AARE's desktop head unit does (`--adb-target tcp:5277` through `adb forward`, or
`--host <phone>` over Wi-Fi, which needs no ADB). Approve its fingerprint on the phone.

For a car, connect the cable and tap **Use USB**. The app does not register for USB attach events, so
plugging in still opens Android Auto as before. For wireless, pair the phone with the car first, then
tap **Use wireless** and choose the car. If Android Auto connects by itself, turn off its wireless
mode for the test, or the two compete for the car.

The wireless tests need an emulator with a WPA2 network and a stand-in car:

```bash
emulator -avd <name> -netsim-args "--wifi-ssid=TestCar --wifi-password=test-car-pass"
```

Then follow `poc/tools/fake_wireless_car.py`, connect a head unit to its port 5289, and run
`WirelessLinkTest` with `-e car true`.

## Tested

On an Android 12 x86_64 emulator without hardware acceleration, 24 December 2026:

| | Result |
|---|---|
| Unit tests, including a scripted head unit over TLS | 48 pass |
| Dashboard shown by AARE's desktop head unit, 1280x720, 800x480, 720x1280 | Pass |
| 50:50, 30:70 and triple layouts; touch in each of three panes | Pass |
| Sketch pane locked when the car stops being parked | Pass |
| Reverse camera: stream stops, then resumes | Pass |
| Reconnect after a dropped TCP link; no reconnect after goodbye or refusal | Pass |
| Test tone: focus granted and stream started | Pass; not heard, the test machine has no sound device |
| Wireless: setup, joining a WPA2 network, then AARE's head unit over it | Pass, with a socket in place of Bluetooth |
| Wireless: wrong password, cancelling, Wi-Fi lost mid-session, Wi-Fi off | Pass |
| Google's Desktop Head Unit 2.0 | **Refused**: `Invalid peer certificate name`, status -3 |

The wireless setup was checked only against this repo's own stand-in, so a misreading of the protocol
would be on both sides. Android's dialog was pre-approved from the shell.

Not tested: any real phone or car, Bluetooth, ARM64, USB, Android 13 and later, Developer Options off, frame rate,
latency, battery and heat. The emulator encoded 1 to 5 frames a second, which says nothing about a phone.

## Blockers

1. **Authentication.** Google's receiver library accepts only the phone certificate Google issued to
   its own Android Auto app (seen here with Google's Desktop Head Unit). AARE documents the same for
   most factory head units. Box Mode presents a key made
   on the phone, so those units refuse it. AARE and Open Android Auto get past this with the
   certificate and private key extracted from Google's app. Box Mode does not and must not: it reports
   the refusal, never retries it, and never tries another identity. Only a certificate issued to
   AutoBridge would change this.
2. **Real hardware.** Everything under "Not tested" above.
3. **Provenance.** See below.

Wireless does not change the first blocker: a unit that refuses the certificate over USB refuses it
over Wi-Fi.

Not built: starting by itself when the car's Bluetooth connects, the different message order some
aftermarket wireless adapters want, and AutoBridge's navigation, media, radio, browser and OBD screens, which live
in `:app` and would come with integration. Hardware keys only leave full screen.

## License

MIT, like the rest of AutoBridge. AARE and Open Android Auto are GPL-3.0. No file of theirs is here,
`.proto` files included, and neither is a dependency.

It is **not a clean-room implementation**. The author read both projects' source to learn message
numbers, field numbers and head unit behaviour, then wrote this code.

**Decision (24 December 2026):** Box Mode stays a separate experimental app. None of it is merged into
`:app`, and `:app` must not depend on it. Merging later needs a new decision about provenance: accept
this code as MIT, or have it rewritten from a written specification by someone who has not read the
GPL code.
