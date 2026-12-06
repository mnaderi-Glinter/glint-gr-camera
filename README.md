# Glint grossing table camera

An overhead phone (Samsung S26 Ultra now, S23 Ultra later) photographs the grossing table.
**Everything runs on the phone**: no server, no API key, no cloud billing. For each sample it:

1. Finds four printed markers on the table and flattens the area between them (OpenCV).
2. Finds every object in that one area and sorts it by size, shape and colour: tissue,
   cassette (~41 x 28 mm), slide (75 x 25 mm or its label end), container, glove, instrument.
   Reads text and barcodes on each object (Google ML Kit, on-device and offline); an object
   with printed text is a label, never tissue.
3. Matches that text to the study's Glint sample IDs. If it can't, the phone says
   "I can't find a matching sample ID. Say the sample ID, or say skip, or retake."
4. Measures each tissue piece in mm (OpenCV).
5. Saves the photo, the flattened work area and an annotated image to Drive and adds one row to the
   study sheet's **Grossing** tab, signed in as the operator's Google account.

```
phone app (android/app)  -- ML Kit OCR + barcodes, OpenCV markers + measurement (android/core)
      |
      +--> Google Drive + Sheets (REST, user's own Google sign-in)
```

Images go only to Glint's Google Drive. Nothing is sent to Anthropic or any AI service.
AI tagging (organ, quality) is a possible later add-on, off by default, to be decided on cost.

## Table setup

Four markers (ids 0-3, print with `python tools/make_markers.py --size-mm 40`) at the corners
of the work area: 0 top-left, 1 top-right, 2 bottom-right, 3 bottom-left as the camera sees it.
Default: marker centres 400 x 300 mm apart (Settings > Marker layout). Everything between them
is one zone; no taped boxes.

Use a plain, dark, matte mat (dark grey or black; not blue, which reads as a glove) so white
labels, cassettes and pale tissue stand out. A printed grid is fine (lines under 1.5 mm are
ignored). Objects touching the edge of the area, and overlapping objects, may be mis-sorted.
The camera uses 3x zoom by default so the work area fills the frame at ~1 m.

## Where things go

- Images: Lab shared drive / `Grossing-Accessioning Images` / `<project>` / `<capture #>_<sample ID>` /
  `0007_26-341-98787_overview.jpg`, `_workarea.jpg`, `_annotated.jpg`. Unmatched: `0007_UNMATCHED`.
- Sample IDs: read from every sample list for the project (Google Sheet or .xlsx whose name
  contains the project ID, in the sample-lists folder). Lists are only read, never changed. Any
  layout: the app finds the header row and ID columns; Glint IDs and Epredia strings
  (`$26-436 TYR!@G1-58_L`) are used when present, otherwise animal/sample IDs (+ tissue).
- Rows: `Grossing log <project>` Google Sheet in the project's image folder, tab **Grossing**.

Grossing tab: A capture #, B cassette text, C slide text, D container text, E barcode,
F dictated ID, G sample ID, H match status, I ID source, J-L tissue length / width (largest piece)
and total area, M pieces, N objects seen, O folder, P overview, Q annotated, R work area,
S date/time, T project, U operator, V flags.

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
- Open the app and sign in as the lab account (scientist@glintlab.com). It needs edit access
  (Content manager) to the Lab shared drive. Sign in again from the app if Google asks.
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
- Sample-list reading is heuristic; check the loaded ID count shown after choosing a project.
- No hands-free "capture" voice command or automatic trigger yet; button or pedal only.
