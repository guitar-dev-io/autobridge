# Place search

Updated: 2026-12-31 (Google results in the list added)

One search box over three sources, on the phone's map page and the navigation page. The car's
search uses the first two.

| Source | Used for | Network |
|---|---|---|
| OpenStreetMap: Nominatim (Search pressed, places near, details) and Photon (while typing, and with Search) | Names, addresses, kinds of place, opening hours, phone, website | Yes |
| The downloaded offline map | Names and kinds of place, while typing too | No |
| Google | Its own window, one press further. In the list only with the switch below | Yes |

## Modes

Settings › Map and navigation › Find places.

- **Both** (default): OpenStreetMap and the downloaded map as one list, ranked and without
  doubles, with "in Google Maps" as the last row.
- **OpenStreetMap**: nothing leads to Google.
- **Google**: Search opens Google. Nothing typed is sent to another server; suggestions come from
  the downloaded map. Without a network, and in the car, it works as Both does.

## Google results in the list (off by default)

Settings › Map and navigation › Place search › **Google results in the list**, shown in the **Both**
mode. This reverses the position below for a user who switches it on.

- Suggestions while typing and search only: name, address and position. No details, reviews, photos
  or hours come from Google.
- The endpoints are the ones google.com/maps calls itself, asked without a key, account or cookie,
  with AutoBridge's own User-Agent. The request format was read from the browser's own requests; no
  third-party code was used.
- Google's results are shown alone and in Google's order, in the list, on AutoBridge's map, on the
  phone and in the car.
- The terms points below apply: it breaks 3.2.3(a), (e) and (f), and the switch says so.
- Google is not asked again for 30 minutes after a 403, 429, 503, a captcha or consent page, or an
  answer that does not read as expected, and for a minute after a timeout or another error.
  OpenStreetMap and the downloaded map answer meanwhile, and also when Google finds nothing. Nothing
  is done to get round a block.
- Sent to Google: the words (while typing too, unless "Suggest places while typing" is off), the app
  language, the position to about a kilometre (central Bangkok when there is none) and, as with any
  request, the IP address. The region is fixed to Thailand (`gl=th`).
- Fragile: the answers are arrays read by position and Google can change them at any time. Results do
  not always equal the website's, above all for half-typed English words and long result lists.

With the switch off, or in another mode, no such request is made.

## Why Google is not in the list by default

Checked 2026-12-28 against the Google Maps Platform terms:

- Places API content may not be used with a map that is not Google's (3.2.3(e)). AutoBridge draws
  with MapLibre.
- It may not be used in embedded vehicle systems (3.2.3(f)), so the car never shows it.
- Reading Google's own web endpoints without a key is scraping (3.2.3(a)). [Vela](https://github.com/PimpinPumpkin/Vela)
  does that; AutoBridge only with the switch above.
- Places UI Kit, Google's ready-made windows, may stand beside another map (Service Terms 16.1).

What is left within the terms is used:

1. **Hand over** (every build, no key): opens Google Maps with the words. A place found there comes
   back through Share › AutoBridge. "Reviews and photos in Google" on a place's card works the same way.
2. **Google's window in the app** (`-Pautobridge.googlePlaces=true`, off by default): needs the
   user's own key with Places UI Kit enabled, and Google bills its owner. The key is encrypted on the
   phone and left out of backups. AutoBridge keeps only the position, for 30 days, under the words
   the user typed; Google's name for the place is not copied.

Vela is GPL-3.0 and AutoBridge is MIT: ideas were taken from it, no code.

## Privacy

- Typing sends the letters and the region (to about ten kilometres) to Photon, unless
  "Suggest places while typing" is off or the mode is Google. Nominatim is never asked while typing:
  its usage policy forbids it.
- Search sends the words and the region; places near send the area to about a kilometre.
- With the map moved more than five kilometres away, that part of the map is searched instead.
- Opening a place asks Nominatim for its hours, phone and website, by its OpenStreetMap number.
- Nominatim gets at most one request a second, and a server that answers "too many" (429) is left
  alone for a minute.

## Offline

After a region is downloaded its names are written to `places.1.txt` beside the map, in the
background. For all of Thailand: 256,000 places, 32 MB, 40 seconds on an emulator. Hours, phone and
website are not in the map, so an offline card shows the name, area and distance only.

## Code

`common/.../navigation/search`: `PlaceSearch` (the engine), `PlaceRank` (order and doubles),
`GooglePlaces` (the switch above),
`PlaceText` (Thai spelling and abbreviations), `PlaceTiles` and `PlaceIndex` (offline),
`PlaceDetails` (hours). `app/.../navigation/search/GoogleSearch.kt`, `:googleplaces`.
