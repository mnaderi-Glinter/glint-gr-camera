# Glint grossing table camera

An overhead phone (Samsung S26 Ultra now, S23 Ultra later) photographs the grossing table.
**Everything runs on the phone**: no server, no API key, no cloud billing. For each sample it:

1. Finds four printed markers on the table and flattens the taped zones (OpenCV).
2. Reads the text in the cassette, slide and container zones, plus any barcode
   (Google ML Kit, on-device and offline).
3. Matches that text to the study's Glint sample IDs. If it can't, the phone says
   "I can't find a matching sample ID. Say the sample ID, or say skip, or retake."
4. Measures the tissue in the tissue zone in mm (OpenCV).
5. Saves the photo and the measured tissue image to Drive and adds one row to the
   study sheet's **Grossing** tab, signed in as the operator's Google account.

```
phone app (android/app)  -- ML Kit OCR + barcodes, OpenCV markers + measurement (android/core)
      |
      +--> Google Drive + Sheets (REST, user's own Google sign-in)
```

Images go only to Glint's Google Drive. Nothing is sent to Anthropic or any AI service.
AI tagging (organ, quality) is a possible later add-on, off by default, to be decided on cost.

## Table layout

Four markers (ids 0-3, print with `python tools/make_markers.py --size-mm 40`) at the corners
of the work area: 0 top-left, 1 top-right, 2 bottom-right, 3 bottom-left as the camera sees it.
Default layout, in mm from marker 0's centre (change in the app under Settings > Table layout):

| Zone | x, y, width, height | Goes to |
|---|---|---|
| Marker centres | 400 x 300 rectangle | calibration |
| Tissue | 15, 15, 230, 270 | tissue length / width / area |
| Container label | 260, 15, 125, 125 | column D |
| Cassette | 260, 155, 60, 130 | column B |
| Slide | 330, 155, 55, 130 | column C |

Outline the zones with coloured tape. The tissue zone should be plain table (a printed grid is
fine; lines thinner than 1.5 mm are ignored). Blue gloves and pieces touching the zone edge are
flagged. The camera uses 3x zoom by default so the work area fills the frame at ~1 m.

## Where things go

- Images: Lab shared drive / `Grossing-Accessioning Images` / `<project>` / `<capture #>_<sample ID>` /
  `0007_26-341-98787_overview.jpg`, `_tissue.jpg`, `_annotated.jpg`. Unmatched: `0007_UNMATCHED`.
- Rows: the study's Google Sheet in the sample-lists folder (name contains the project ID).
  Sample IDs come from its **Glint IDs** tab (column A = Glint ID, further columns = aliases).
  Rows are appended to its **Grossing** tab (created if missing). No study Google Sheet:
  rows go to `Grossing log <project>` in the project's image folder.

Grossing tab: A capture #, B cassette text, C slide text, D container text, E barcode,
F dictated ID, G sample ID, H match status, I ID source, J-L tissue length / width (largest piece)
and total area, M pieces, N folder, O overview, P annotated, Q tissue image, R date/time,
S project, T operator, U flags.

## Setup

### Google sign-in (once, in Google Cloud project `glint-grosscam`)
- OAuth consent screen: Internal (glintlab.com users only).
- Credentials > OAuth client ID > Android: package `com.glintlab.grosscam`,
  SHA-1 `CA:37:2A:BE:22:3C:15:A6:F0:A4:83:EE:ED:65:7E:76:F8:9C:1C:5A`
  (the fixed debug key in `android/keystore/`, used by every CI build).
- Drive and Sheets APIs enabled (done). No billing needed.

### Phone
- Download the APK from the latest CI run (Actions > `glint-grossing-cam-debug-apk`), install
  it (allow "install unknown apps").
- Open the app, sign in with a glintlab.com Google account that can edit the Lab shared drive.
- Enter the project ID (e.g. 26-436). Settings: operator initials, zoom, layout.
- Pair a Bluetooth camera shutter or foot pedal: any volume, Enter, Space or Camera key takes a
  photo; when the app is waiting for a spoken ID, a press starts listening again.
- Photos that fail to upload stay on the phone; tap **Send pending**.

## Development

- `android/core`: plain Kotlin (matching, layout, measurement, Drive/Sheets client) with desktop
  tests: `cd android && ./gradlew :core:test`.
- `android/app`: the Android app. CI builds the APK.
- `service/`: earlier Python prototype (Claude vision + server). Kept as a reference and an
  offline tool for testing photos on a computer; not used by the app.

## Not done yet

- Not yet tested on real photos from the table; thresholds and zoom will need tuning.
- Many study sample lists are .xlsx; the app needs a Google Sheet with a **Glint IDs** tab.
- No hands-free "capture" voice command or automatic trigger yet; button or pedal only.
