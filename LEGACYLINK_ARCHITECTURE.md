# AutoBridge LegacyLink: architecture

LegacyLink puts AutoBridge on a car screen that has no Android Auto or CarPlay, by using a screen
Android itself can see (HDMI or USB-C DisplayPort from the phone, or a wireless display) and,
experimentally, a Bluetooth/USB HID touch device for input. No box, no root, no accessibility
service, no video encoding.

Status of each part: [LEGACYLINK_IMPLEMENTATION_STATUS.md](LEGACYLINK_IMPLEMENTATION_STATUS.md).

## Audit of the existing project (before LegacyLink)

| Area asked about | What the project really has | For LegacyLink |
|---|---|---|
| Android Auto protocol | None of its own. Android Auto is reached through the Car App Library (`car/`) and, in sideload flavors, the unofficial `aauto.aar` | Untouched |
| Connection manager | `car/CarConnectionMonitor` observes the host's `CarConnection`; nothing selects a transport | New, separate `legacylink/` |
| Canvas renderer | `car/HomeDashboardRenderer` + `HomeDashboardLayout` (pure geometry and hit-testing) | **Reused as is** |
| Theme engine | `AppearanceStore` → `ThemeHolder` → `HomeDashboardLook` | **Reused as is** |
| Display management | `display/RearDisplays` picks an external presentation display; `rear/RearScreenActivity` launches onto it | **Reused** (same selection rule and launch pattern) |
| Surface management | `display/CarSurfaceCanvas` draws on a car host `Surface` | Not needed: a normal window draws itself |
| Input manager | `input/` injects into other apps through Accessibility or Shizuku | Not used; LegacyLink only dispatches into its own views |
| Bluetooth manager | OBD BLE transport and a connect-broadcast receiver; no HID code | New, on Android's `InputDevice` |
| Virtual display | Car browser, Duo Screen and mirroring create private `AutoBridge…` displays | Excluded from display selection |
| DuoScreen | `:duoscreen` (sideload flavors; needs Shizuku, root or ADB) | Reused on the legacy display; see below |
| Feature flags | Build flags and `FeaturePolicy` | Runtime flag `enabled`, off by default; `FeaturePolicy` honoured |
| Navigation | No native maps | A web map in the second pane |
| Audio routing | Media3 session; Android chooses the output | Unchanged |
| Lifecycle | `AutoBridgeApplication` | One `LegacyLink.install` call |
| Simulators / DHU tools | `scripts/dhu-*.sh` drive Google's Desktop Head Unit (Android Auto only) | New `tools/legacylink-simulator/` |
| Settings UI | `MainActivity` + `AutoBridgeDesign` pages | One link under Car & Connection |

Developed from scratch because nothing existed: the session controller, profiles, viewport and
calibration maths, the HID input bridge, the settings page and the simulator. The one change to
existing car code is moving `sessionItem()` into `ContinueItem.of(context, playback)` so the car home
and LegacyLink share it.

## Shape

```
                 AutoBridgeApplication
                          │ install()
   LegacyLinkSettings ─▶ LegacyLink ── DisplayManager.DisplayListener
   (SharedPreferences)     │  status: StateFlow<LinkStatus>  (rules in LegacyLinkRules)
                           ▼  ActivityOptions.setLaunchDisplayId
                  LegacyDisplayActivity ───────────── on the external display
                           │
                       LegacyStage   LegacyViewport (fit/fill/stretch, overscan, density)
                        ├─ LegacyHomeView   HomeDashboardRenderer + Layout + Look
                        └─ LegacyPanelView  clock/media, or web page   (LegacyPaneLayout)

 HID device ─▶ Android ─▶ LegacyInputActivity (phone) ─┐
 Simulator ─▶ SimulatorTransport (debug) ─▶ HID report ├─▶ LegacyInput ─▶ topWindow.dispatchTouchEvent
                               ContactTracker ─────────┘    TouchCalibration
```

- **`ConnectionMode`**: `ANDROID_AUTO`, `LEGACY_HDMI`, `LEGACY_HDMI_HID`, `LEGACY_SIMULATOR`,
  `WIRELESS_DISPLAY`. Wired and wireless Android Auto are one mode: the app can neither choose nor
  observe the transport.
- With the flag off or the mode on `ANDROID_AUTO`, no display listener and no lifecycle callbacks
  are registered. Switching back closes every LegacyLink window.

## Output

`LegacyDisplayActivity` is an ordinary activity launched on the external display. Views draw straight
into its window: **no MediaProjection, no bitmap copy, no encoder** (the simulator's preview does copy
the window with `PixelCopy`, in debug builds only). It was chosen over `Presentation` because it
survives the phone being used for something else and lets AutoBridge's existing screens (library,
player, browser, weather, gauges) open on the same display.

`Presentation` is the fallback when Android refuses activities on that display
(`isActivityStartAllowedOnDisplay`): the home is then shown only while the settings page is open and
cannot open other screens.

Automatic reconnect uses `onDisplayAdded`. Android 10+ silently drops background activity launches,
so from the background a notification is posted instead, unless the user has granted "Display over
other apps".

## Input

Android routes a HID touch screen or mouse with no port association to the **default display**. The
public API gives an app no way to re-route it, and injecting events needs privileges this feature
must not require. So:

1. If Android does deliver events to the external display (some devices and versions may), they
   reach the window directly and get the calibration applied.
2. Otherwise the user opens the **input bridge** on the phone. It takes events from external devices,
   turns screen coordinates into fractions, applies the calibration and dispatches them into
   AutoBridge's own window on the external display.

Limits of (2): phone screen on and unlocked with the bridge in front; Home and system gestures stay
with the phone; only AutoBridge's screens can be driven; dialogs and the on-screen keyboard are
separate windows that bridged events do not reach. It is **experimental and unverified on hardware**.

Calibration is an affine map over screen fractions, solved from three taps. It covers offset, scale,
mirroring, rotation and overscan on the input side.

## DuoScreen and splitting

- **LegacyLink split** (all flavors, no privilege): home plus a second pane, side by side or stacked,
  50:50 / 70:30 / 30:70. Both are AutoBridge views with their own touch regions.
- **Duo Screen** (personal/lab): `LegacyDuoScreenActivity` gives the existing `DuoScreenHost`
  session a `SurfaceView` on the external display. Third-party apps still need Shizuku, root or ADB,
  exactly as on Android Auto, and there is one session per process.

## Security and safety

- No new permissions. All new activities are unexported.
- The simulator endpoint exists only in the debug source set: an abstract Unix socket that serves the
  adb shell or root uid and nobody else. Release builds compile an empty stub.
- HDMI carries no vehicle speed. LegacyLink warns on enable and unlocks nothing: the screens it opens
  are the existing ones, with their existing policy.
