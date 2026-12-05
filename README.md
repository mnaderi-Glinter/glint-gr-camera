# Glint grossing table camera

An overhead phone (Samsung S26 Ultra now, S23 Ultra later) photographs the grossing table.
For each sample it:

1. Finds the tissue, container, cassette, slide, hand and scalpel in the photo (Claude vision).
2. Reads the text on the cassette, slide and container, plus any barcode.
3. Matches that text to the study's Glint sample IDs. If it can't, the phone asks the
   person to say the ID ("say the sample ID, or say skip").
4. Measures each tissue piece in mm, using four printed markers on the table.
5. Saves the photo, close-ups and an annotated image to Drive, and adds one row to the
   study sheet's **Grossing** tab.

```
phone app (android/)  --photo-->  cloud service (service/)  --> Claude API (read + locate)
      ^  speaks result / asks for ID        |                 --> OpenCV (measure, barcodes)
      +-------------------------------------+                 --> Google Drive + Sheets
```

## Where things go

- Images: Lab shared drive / `Grossing-Accessioning Images` / `<project>` / `<capture #>_<sample ID>` /
  `0007_G1-58_L_01_overview.jpg`, `_02_tissue.jpg`, `_03_cassette.jpg`, `_04_slide.jpg`,
  `_05_container.jpg`, `_06_annotated.jpg`, `_analysis.json`.
  Unmatched: `0007_UNMATCHED` (renamed when the ID is given by voice).
- Rows: the study's Google Sheet in the sample-lists folder (name contains the project ID).
  The service reads sample IDs from its **Glint IDs** tab (column A = Glint ID, further
  columns = aliases such as client or animal IDs) and appends to its **Grossing** tab,
  creating it if missing. No study sheet found: rows go to `Grossing log (no study sheet)`
  in the images folder.

Grossing tab columns: A capture #, B cassette text, C slide text, D container text,
E barcode, F dictated ID, G sample ID, H match status, I ID source, J-L tissue length,
width, area, M pieces, N objects detected, O sample folder, P overview, Q annotated,
R close-ups, S date/time, T project, U operator, V flags.

## Data and privacy

- Claude is called with an API key from **Glint's own Claude Console organization**, under
  Anthropic's Commercial Terms: Anthropic may not train models on inputs or outputs.
  API data is deleted within 30 days by default; a Zero Data Retention agreement can be
  requested for human-tissue studies.
- The service sends each image in a single request. It uses no Files API, feedback or
  conversation storage.
- `GR_AI_ENABLED=0` turns Claude off entirely (barcodes and voice only).

## Setup

### 1. Table
- Print `tools/make_markers.py` output (`python tools/make_markers.py --size-mm 40`) at 100 %.
- Stick markers 0-3 at the corners of the grossing area (0 top-left, 1 top-right,
  2 bottom-right, 3 bottom-left as the camera sees it). Cover with clear tape.
- Measure the distance between marker **centres** and set `GR_MARKER_RECT_MM="width,height"`.

### 2. Google
- Create a Google Cloud service account. Add its email to the **Lab** shared drive as
  *Content manager*. Enable the Drive and Sheets APIs on the project.

### 3. Cloud service (`service/`)
Environment variables:

| Variable | Meaning |
|---|---|
| `ANTHROPIC_API_KEY` | Key from Glint's Claude Console organization |
| `GR_SERVICE_TOKEN` | Shared secret; the phone sends it as `X-API-Key` |
| `GR_MARKER_RECT_MM` | Marker centre rectangle, e.g. `400,300` |
| `GR_CLAUDE_MODEL` | Default `claude-opus-5-5` |
| `GR_CLAUDE_EFFORT` | Default `low` |
| `GR_IMAGES_FOLDER_ID`, `GR_SAMPLE_LISTS_FOLDER_ID` | Default to the Glint folders |
| `GOOGLE_APPLICATION_CREDENTIALS` | Only when running outside Cloud Run |

Deploy on Google Cloud Run (uses the service account directly):

```
cd service
gcloud run deploy glint-grosscam --source . --region us-west1 \
  --service-account <sa-email> --set-env-vars GR_MARKER_RECT_MM=400,300 \
  --set-secrets ANTHROPIC_API_KEY=anthropic-key:latest,GR_SERVICE_TOKEN=grosscam-token:latest
```

### 4. Phone (`android/`)
- Download the APK from the latest CI run (Actions -> `glint-grossing-cam-debug-apk`), copy to
  the phone, allow "install unknown apps", install.
- Settings: server URL (Cloud Run URL), API key (= `GR_SERVICE_TOKEN`), operator initials.
- Pair a Bluetooth camera shutter or foot pedal. Any volume, Enter, Space or Camera key
  press takes a photo; when the app is waiting for an answer, a press starts listening again.
- Keep the phone on a charger; the screen stays on while the app is open.

## Try it on photos without Google

```
python -m venv .venv && . .venv/bin/activate
pip install -r service/requirements.txt pytest httpx
cd service
python -m pytest -q                                   # offline tests
python -m grosscam.cli photo.jpg --ids ids.csv --out out/      # needs ANTHROPIC_API_KEY
python -m grosscam.cli photo.jpg --no-ai --out out/            # barcodes + markers only
```

## Cost

One Claude call per photo, about $0.02 to $0.05 with Opus 5.5 at low effort
(about 4,800 image tokens and 1,000 output tokens). Set `GR_CLAUDE_MODEL=claude-sonnet-5-5`
to halve that if reading accuracy holds up on real photos.

## Status / not done yet

- Not yet tested on real photos from the table; thresholds will need tuning.
- Pending voice answers are held in memory (one Cloud Run instance; set `--max-instances 1`).
- No hands-free "capture" voice command or automatic trigger yet; button or pedal only.
- Only the first tissue piece's size goes in columns J-L; all pieces are in `_analysis.json`.
