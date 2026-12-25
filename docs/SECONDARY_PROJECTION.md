# Secondary projection: the Android Auto cluster map inside AutoBridge

**Status: experimental, off by default, sideload flavors (`personal`, `lab`) only. It has not been
run against a real Android Auto or a real Google Maps picture.** Everything marked "verified" below
was verified against a test peer that ships only in the test code; see [Testing](#5-testing-results).

What it does: AutoBridge acts as an Android Auto *head unit* that has a second screen of type
"cluster". A phone that accepts it encodes the navigation map for that screen as its own H.264
stream, and AutoBridge decodes it straight onto a surface: in a dashboard widget, or in a Duo Screen
pane next to something else.

## 1. Existing architecture, and what was reused

| Area | What was there | Used here |
|---|---|---|
| Android Auto projection | AutoBridge is an app *on* the phone: template car app plus `CATEGORY_PROJECTION` services through `aauto.aar`. It only ever produces pictures for a car. | Nothing to reuse for receiving: that is the other end of the protocol. New module `:aareceiver`. |
| Duo Screen | `DuoScreenController`, `DuoScreenCompositor` (one `SurfaceTexture` per pane, drawn by GL), presets, draggable seam, store | All of it. A pane can now hold a `DuoPaneSource`, which draws on the pane's surface itself, instead of an app on a virtual display. |
| Virtual displays | `DuoScreenDisplays`: one per pane, filled by launching an app through Shizuku, root or ADB | Unchanged for app panes. A projected pane needs none, so it needs no privileges. |
| Video decoder | `H264Decoder`: asynchronous `MediaCodec` to `Surface` (remote streaming) | Reused, with additions below. |
| Reconnecting | `ReconnectPolicy` | Reused. |
| Dashboard | `GaugeCarRenderer` drawn by `CarGaugesScreen` | Reused; the frame building moved to `LiveGauges` so the car and the phone share it. |
| Touch | Duo Screen injects into virtual displays | For the main Android Auto picture, taps and swipes go back over the link. The cluster takes none. |
| Connection state | `CarConnectionMonitor`, `ParkingStateStore` | Reused: the feature stands back while a car is connected, and tells the phone "parked" only when that is known. |

## 2. Source compatibility

What the two reference projects do, and what carries over to Android:

| Idea | mst2-cluster-nav-android-auto | mib-cluster-map | Here |
|---|---|---|---|
| Offer a second video sink with a display id and type "cluster" | yes | yes | yes |
| Give the cluster its own input service, without a touchscreen, or the phone refuses it | yes | yes | yes |
| H.264 access units, acknowledged per frame | yes | yes | yes |
| Restart at a key frame by giving video focus up and taking it back | yes | yes | yes |
| Turn-by-turn data beside the picture | yes | yes | yes |
| Hooking the unit's own Android Auto process | yes | yes | **no**: needs a rooted head unit |
| QNX screen, displayable ids, MOST video, fixed cluster sizes | yes | yes | **no**: MIB hardware only |

Neither runs on a phone. They change a *head unit*, which already owns the Android Auto link.

### Can the same phone receive it, without root, Shizuku, Wireless debugging or Developer options?

**On a current Android Auto: no.** The receiver itself needs none of those. The obstacle is getting
Android Auto to connect to an app on its own phone:

- The picture already going to a car cannot be read. It is encrypted between Android Auto and the
  car, and Android Auto serves one head unit at a time.
- Android Auto had an activity that any app could use to start a session to a given address. Since
  about version 17.4 it is not exported, and only root brings it back. AutoBridge checks the
  installed version through the package manager and uses the activity if it is still open.
- What is left on the same phone is Android Auto's *own* "Start head unit server", in Android Auto's
  developer settings. That is not Android's Developer options, but it is a developer menu and has to
  be started by hand each time.
- **A certificate is always required**, on the same phone or another one. See the next section.

The most practical set-up is two devices: Android Auto on one phone, AutoBridge on another device on
the same Wi-Fi.

### Authentication: is there a session to add a second video sink to?

**No.** Every link AutoBridge has was checked:

| Link | Authenticated by | Role | Can carry a cluster sink? |
|---|---|---|---|
| Template car app (`AutoBridgeCarAppService`) | Android Auto, binder on the phone | App | No. The host owns the head unit session; an app gets one template surface. |
| `CATEGORY_PROJECTION` services (`aauto.aar`) | Android Auto, binder on the phone | App | No. Its cluster classes send turn data *to* the car, they do not receive a picture. |
| Remote streaming (`WebSocketTransport`) | Web TLS, optional token | Client of a stream host | No. Not the Android Auto protocol. |
| Rear screen (`RearServer`) | Pairing token | HTTP server | No video. |
| Duo Screen ADB (`DuoScreenAdbOps`) | ADB's own RSA key and pairing | ADB client | No. An ADB key means nothing to Android Auto. |

Displays are announced by the **head unit**, in the service discovery response right after
authentication. An app on the phone is not a party to that exchange and has no call to add one. So
the sink has to be offered by whoever holds the head unit's certificate, which is the car (or DHU),
and never AutoBridge in its present role. That is why `:aareceiver` is a session of
its own, and why the existing connections were left alone.

The one way to get a cluster sink into the *existing* car session is the way of
mst2-cluster-nav-android-auto: change the car's own receiver. It runs inside the already authenticated
process of a rooted MIB unit. AutoBridge has no such process; of that project only the message layout
and the order of events apply.

### RSA, certificates and TLS, compared with Google's DHU

The Desktop Head Unit 2.0 and 2.1 for Linux, from Google's SDK repository, were used as the reference
head unit. They were run unmodified, and connected to a stand-in phone that kept certificate checking
**on**, with a throwaway root.

| Observed | DHU 2.0 and 2.1 | `:aareceiver` |
|---|---|---|
| Protocol version asked for | 1.7 | 1.7 |
| Who is the TLS client | Head unit | Head unit |
| TLS | 1.2 agreed (1.3 also offered) | 1.2 only |
| Head unit certificate | RSA 2048, SHA-256, issuer "Google Automotive Link" | Whatever the user imports; RSA or EC is read |
| Proof of the key | CertificateVerify, RSA-PSS SHA-256 | From the platform's TLS |
| Stand-in phone's verdict | `unknown_ca`: refused | `unknown_ca`: refused with a foreign certificate |
| Afterwards | Ends: "Shutting down connection due to auth failure" | Ends: "certificate refused", no retries |
| Cluster display (DHU 2.1, `cluster.ini`) | 800x480, 160 dpi, d-pad keys, no touch | 800x480, 140 dpi, d-pad keys, no touch |

So RSA, TLS and the protocol version are compatible. **The real blocker is the certificate**: a phone
accepts a head unit only if Google's automotive root signed it, and Google issues those to head unit
makers. The DHU works because Google built one into it. That key belongs to Google, the SDK license
forbids taking it out, and AutoBridge does not. There is no fault to fix in AutoBridge's code that
would replace it.

Checking is mandatory in both directions here: the import must hold the root certificate too, and a
phone whose certificate that root did not issue is refused before it is told anything.

### Trying the real cluster stream with DHU

This needs a phone with Android Auto and a computer. It shows whether Google Maps on that phone sends
a cluster map at all, before anyone looks for a certificate. The cluster display needs DHU 2.1, which
is in the SDK's beta channel:

```bash
sdkmanager --channel=1 "extras;google;auto"
```

Start the head unit server in Android Auto's developer menu, then, in the DHU's folder:

```bash
adb forward tcp:5277 tcp:5277
```

```bash
./desktop-head-unit -c config/default_720p.ini -c config/cluster.ini
```

A second window opens for the cluster. The picture stays in the DHU: it documents no way to pass it on.

### The alternative: Google's Navigation SDK

It draws Google's map and guidance inside AutoBridge itself, so it needs no head unit certificate, no
second phone, and none of root, Shizuku or developer settings. It is *not* the Google Maps app's
stream: routes are planned in AutoBridge, and the user's Google Maps history, saved places and running
navigation are not in it.

| Question | Finding |
|---|---|
| Fits the widget and Duo Screen? | Yes, technically: its map is a view, so it could be another `DuoPaneSource`. |
| Android Auto | Google documents a `NavigationViewForAuto` for car screens. |
| Cost | Needs an API key and billing. Charged per destination, the first 1,000 a month free; current rates have to be read from Google's price list. |
| Rules | Terms dialog on first use, attribution never covered. Google's consent is needed for products that resemble Google Maps and for embedded devices; projection such as Android Auto is excepted. |
| Conflicts | Cannot be in one app with the Maps SDK. AutoBridge does not use that. |
| Not settled | Whether two maps may run at once, and whether a map beside other apps' content is allowed. Google's policy page has to be read for that; it could not be opened from the build machine. |

**Recommendation:** for a map that works for everyone in a released app, the Navigation SDK is the
only supported route. It needs the owner's Google Cloud account and a decision on cost, so it is not
started here. `:aareceiver` stays an experiment for people who have a certificate of their own.

## 3. Implementation

```
Android Auto ──TCP + TLS──► ReceiverSession ──access units──► H264Decoder ──► Surface
 (phone)        :aareceiver       │                (one per picture)          ├ NavMapView (TextureView)
                                  └─ turn data, night, driving, touch         └ Duo Screen pane (SurfaceTexture)
```

- **`:aareceiver`** holds the protocol only: framing, TLS, service discovery, the video channels,
  navigation messages. Plain Kotlin on sockets, so whole sessions run in unit tests.
- **`ClusterLink`** owns the one session and two decoders. Screens hold it while they are visible;
  it survives a rotation or a change of screen and closes five seconds after the last one goes.
- **Read-only map.** The cluster takes no touches, so a tap on the widget toggles full screen, and a
  tap on a pane says it is view only. The main Android Auto pane takes taps and swipes.
- **Attribution.** The map's logo and copyright are drawn into the frame by the phone. The frame is
  always shown whole at its own shape. On the phone, Duo Screen's side tab is left out and
  picture-in-picture is passed over, as both would lie on the map; only the seam's toolbar can, for
  the four seconds after a tap opens it. When the map is not live, a card covers it, so an old map
  cannot pass for the current one.
- **Performance.** The platform's preferred decoder (hardware where there is one) writes onto the
  surface; no bitmaps. The phone is asked to stop encoding the map whenever nothing shows it. A
  damaged picture asks for a key frame, and the waits between requests double.
- **Layouts.** Map + app, map + media player, map + gauges, Android Auto + map; side by side or
  stacked, with Duo Screen's presets and seam. The phone's layout has its own settings file, so the
  car's layout is never touched.
- **Fallback.** With the switch off nothing of this runs. When the map cannot come (no certificate,
  refused, no second screen), the reason is shown at once; the dual display puts the Google Maps app
  in the pane if Duo Screen has its privileges, and the widget offers to open Google Maps.

## 4. Modified files

New: `aareceiver/`, `app/src/projection/java/dev/autobridge/projection/cluster/`,
`strings_cluster.xml` (en, th), `duoscreen/.../source/DuoPaneSource.kt`,
`app/.../car/LiveGauges.kt`, tests, this file.

| Changed | How |
|---|---|
| `duoscreen/.../DuoScreenController.kt` | Panes holding a source; `Place.PHONE`, which keeps the phone's session out of the car's screen-power, media and display bookkeeping. App panes take the same path as before. On the phone only: no side tab, and no picture-in-picture while a source pane is shown. |
| `app/.../obd/Compass.kt` | **Found while testing:** every sensor event asked another process for the display's rotation. On a very slow device this kept the main thread from anything else, and the "Connecting" note stayed on a live map. Now asked four times a second at most; the heading is worked out as before. |
| `duoscreen/.../DuoScreenCompositor.kt`, `DuoScreenLayout.kt` | Optional picture size per pane, shown whole. Unset (all app panes) draws as before. |
| `app/.../remotestream/H264Decoder.kt` | Size and gap callbacks (default: nothing), surface switching without a restart, and a lock: two threads could feed the same unit twice. |
| `app/.../remotestream/H264Nal.kt` | Moved to `:common`, plus a bounds check. |
| `app/.../car/CarGaugesScreen.kt` | Uses `LiveGauges`; same drawing. |
| `app/.../i18n/AppLocale.kt` | **Unrelated bug found while testing:** on Android 10 to 12 the app crashed at every start, because the application context is still null when it is first asked for. |
| `DuoScreenSettingsActivity.kt`, projection manifest, Gradle files | One row to open the set-up page, three non-exported activities, the module. |

To open it: Settings › Duo Screen › "Cluster map (experimental)".

## 5. Testing results

**What the other end was.** Android Auto and Google Maps have not been part of any test. The peer is
a stand-in phone written for the tests (`TestPhone`), over real TCP and TLS, sending real H.264 of a
grey test card. It proves this side of the link, not that Android Auto accepts it.

| Test | Result |
|---|---|
| Unit tests: `:common`, `:duoscreen`, `:aareceiver`, `:app` (personal and safe) | Pass |
| Builds: safe, lab, personal; lint (safe); `check-i18n`, `check-play-manifest`, `check-car-entries` | Pass |
| A phone whose certificate is not from the imported root | Refused, as it must be |
| Google's DHU 2.0 and 2.1 against the stand-in phone, certificate checks on | Protocol 1.7 and TLS 1.2 agreed. Ends at `unknown_ca`: we do not hold the root its certificate comes from |

On an Android 10 emulator (`ClusterOnDeviceTest`, `DecoderCheckTest`):

| Test | Result |
|---|---|
| Two video streams at once, each in its own pane | Pass |
| Side by side, stacked, uneven; screen turned and back | Pass, whole picture every time |
| Tap: reaches the main display at the right pixel; the cluster takes none | Pass |
| Link dropped, then reconnected by itself | Pass, one new session, both pictures back |
| Widget: map, turn data, full screen, 800:480 shape kept | Pass |
| Map beside the gauges; map beside the player | Pass |
| App in the background, then back | Pass, the phone stops sending; the map returns |
| No certificate | Pass, says so and never connects |

The five on-device tests passed on the same app code, but not in one run: four in the last full run,
the fifth on its own after a mistake in the test itself was put right.

**What the emulator cannot show.** It had no hardware help: one real core, software decoder and
software GL. It also distorts decoded video on the way into GL. Pictures were therefore compared with
a reference drawn on the same device without any of the app's code. The bottom quarter is black in
both, so that strip is not checked on screen.

**Not tested:** real Android Auto or Google Maps, a hardware decoder, colours, frame rate, delay, heat
and battery, the "map + app" layout with Shizuku or root, two phones over Wi-Fi, a real car.

## 6. Known limitations

- No real Android Auto has been connected. Whether it accepts this head unit, which offers no media
  or guidance audio, is the first thing to try with a real certificate.
- Same-phone use depends on Android Auto's version, as described above, and never works together
  with a car.
- The main Android Auto pane needs a certificate as much as the cluster does: both are one session.
- While Android Auto is connected to AutoBridge on the same phone, the app's own "connected to a
  car" features may react as if it were a car.
- Swipes on the main Android Auto pane are replayed from the middle of the picture, as Duo Screen
  does in the car; there is no pinch.
- Arranging panes by hand can still put one over the map.
- The media pane shows AutoBridge's own player, not other apps' media.
- USB from a second phone is not implemented; the link is TCP only.

## 7. License compatibility

AutoBridge is MIT.

| Project | License | Used |
|---|---|---|
| mst2-cluster-nav-android-auto | CC BY-NC-SA 4.0 (some bundled tools MIT) | Facts about the protocol only. Non-commercial and share-alike terms cannot be mixed into MIT code. |
| mib-cluster-map | GPL-3.0 | Facts about the protocol only. Its code would put the whole app under the GPL. |
| open-headunit / headunit-revived | AGPL-3.0 | Read for what current Android Auto versions allow. No code. |
| Desktop Head Unit | Android SDK license | Run unmodified for comparison. Not taken apart, not shipped. |
| Bouncy Castle (`bcpkix`) | MIT-style | Test code of this feature; `:duoscreen` already ships it. |

No source, key or certificate from any of them is in this repository; `:aareceiver` was written for
it. This is an engineering reading of the licenses, not legal advice.
