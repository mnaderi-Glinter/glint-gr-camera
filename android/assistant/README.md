# Glint Grossing Assistant (v1)

Stationary phone ~1 m above the grossing station, always on, nobody touches it. Package `com.glintlab.grossassist`.
Shared logic (dialogue, quiet rules, trigger, queue, QC overlay, cloud client) is in `android/core/.../core/assist` with unit tests.

## How it works
- **Consent:** two-sided flip card (`tools/make_flip_card.py`): green ASSIST = ArUco 10, red OFF = ArUco 11. No card = off.
- **Trigger:** green card + movement on the table for ~1.5 s → "Would you like me to assist…?" Green card and no movement for 20 min → one reminder.
- **Mic:** opens only after a question, for the mic window (default 45 s, 30–60 in Settings). Never open while the phone speaks or works (soft click-click while working).
- **Quiet:** "turn the mic off" / "be quiet" closes it at once; twice within 5 min → "I'll be quiet for an hour".
- **Menu:** measure · record sample ID · take a photo · take a note · something else (email/Chat/Asana: not yet).
- **Read-back:** project IDs and sample IDs are read back (IDs spelled digit by digit); nothing is saved without "yes".
- **Sample ID:** label/barcode on cassette, slide or container (on-phone OCR, matched to the project's sample lists, read-only) or dictated. Failures say why (no sample list / read X but not in list / what it sees).
- **Measure:** on-phone OpenCV between the 4 table markers; operator can dictate "12 by 8 by 3". Both saved.
- **QC overlay:** copy of the work-area photo, AI values cyan ("not for reporting"), User values orange, corner box with all values and legend. Original photo + measurements JSON kept.
- **Operator:** "this is Anna" tags later records.
- **Offline:** everything goes to an on-phone queue first; "⚠ Not synced: N" shows until uploaded to Drive (`<root>/<project>/<sample>/`) and the "Assistant" tab of "Grossing log <project>".
- **Cloud (hard cases only):** Glint Bedrock endpoint (Nova 2 Lite) for unclear speech and unreadable label crops; 5 s timeout, on-phone fallback. Text and small crops only.

## Setup on the phone
1. Install `glint-grossing-assistant.apk` from the repo's `phone-test` release.
2. Print the flip card and the 4 table markers at 100%.
3. **Device token:** open the app → Settings → paste the station token into "Paste device token" → Save token → Test connection. It is stored encrypted (Android Keystore) and never shown again. Remove token clears it.
4. Settings: project, operator, mic window, zoom. Sign in with the lab Google account (scientist@glintlab.com).

Google sign-in needs an Android OAuth client in GCP project `glint-grosscam` for package `com.glintlab.grossassist`,
SHA-1 `CA:37:2A:BE:22:3C:15:A6:F0:A4:83:EE:ED:65:7E:76:F8:9C:1C:5A` (same fixed debug key as the camera app). Until then, records stay in the queue.

## Testing without the card
"Test card" button cycles camera → assist → off. "Talk" starts a conversation directly.
