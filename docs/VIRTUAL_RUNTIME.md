# Virtual APK Runtime for Duo Screen: research result

Question: can Duo Screen show two APKs side by side with no Developer Options, ADB, Shizuku, root
or accessibility service? Measured 2026-12-24 on emulators. **Not yet run on a real phone with
debugging off, so nothing in the app may say "No-ADB supported".**

## Answer

| | Result |
|---|---|
| Two instances of our own sample APK, two displays, separate touch and data, ordinary permissions | Works on Android 12, 15 and 17 (`:virtualruntime`) |
| Any app the user picks (Maps, YouTube, ...) | Does not work. See the blocker |
| BlackBox guest on the phone screen | Works on Android 12, 15 and 17 |
| BlackBox guest on a Duo Screen pane | Refused by the system on Android 12, 15 and 17 |

**Blocker.** Android refuses to start an activity on an untrusted virtual display unless the caller
holds `ACTIVITY_EMBEDDING`, which only system and shell have. This includes the app's own activity
on its own display, with `allowEmbedded` set:
`SecurityException: Permission Denial: starting Intent { ...SlotActivity0 } ... with launchDisplayId=2`.
Every engine that hosts guests in proxy activities stops here.

**What is left.** An app may show a `Presentation` on its own display. `:virtualruntime` runs the
guest's Activity in-process with `LocalActivityManager`, answers "which class" through
`AppComponentFactory`, loads its resources with `ResourcesLoader`, puts its view in a Presentation,
and hands touch events to the view tree. The system does not know this Activity exists, hence:

- Dialogs, and anything else that needs an activity window token, throw `BadTokenException`.
- One activity per guest. Its `startActivity` is reported and dropped. The guest's Application
  class, services, receivers and providers do not run.
- Only APKs signed with the host's own key are accepted: a guest has the host's uid and permissions.
- Power button: both panes stop, because the displays share the phone's display group. The Shizuku
  and ADB backends avoid this with trusted displays, which an ordinary app cannot create.
- One non-SDK field is used (`ContextWrapper.mBase`), and `LocalActivityManager` is deprecated.

## Engines read

| | BlackBox (TeguFy, bf1623b7) | VirtualSpace (chiyuan5, b1ff7988) | VirtualApp (ISEKHON, b3c634ad) |
|---|---|---|---|
| Licence | Apache-2.0 | None: may not be used | Says Apache-2.0, contains LGPL-3.0 files (Substrate) |
| Runs an APK | Yes | No: its loader is never called and its hooks only write a log line | Not tried |
| Method | Proxy activities `:p0`..., 87 files of binder and framework proxies, native hooks | `startActivity` with a made-up package name | Proxy activities, native hooks |
| Launch display support | None | None | None |
| Prebuilt binaries | `libdobby.a`, two AARs, `junit.jar`, `empty.jar`; no source or build recipe with them | None | Xposed installer APK |
| Privacy | **Uploads the device's logcat to `logs-sender-api.vercel.app` on a crash, on by default** | - | - |
| Manifest | About 320 permissions merged into the host | - | - |

BlackBox was built outside this repository with the upload code, its address and `INTERNET` removed,
and run only on an offline emulator. None of its code is in this repository. It also ran with
`targetSdk 36` on Android 15. **Engine chosen: none of them.**

## Numbers (emulator, sample APK, Mac under other load)

- Up to 60 fps in each pane on Android 12 and 15; 30-40 on Android 17. Not a phone's figures.
- About 35-45 MB PSS for each of three processes; about 8-12 % of one core each.
- 16 restarts on Android 17 after forced GC: guest 35 to 35 MB, host 36 to 38 MB and level.
- Killed guest: it comes back by itself and the other pane keeps drawing.
- Surface removed and put back, resize, rotation, start while the app is in the background: pass
  (Android 12 or 15).

Not done: Android 13, 14 and 16, a real phone, Android Auto or the DHU, GPU load.

## Try it

```
./gradlew -PvirtualRuntimePoc=1 :virtualruntime-poc:assembleDebug
```

Without the property the three modules are not part of the build. No `:app` flavor depends on them.

No-ADB check on a phone: install the APK by opening it in the file manager, turn off Developer
Options, stop Shizuku, restart the phone, open "VR POC" and press Start. The first line shows the
state of the debugging switches.
