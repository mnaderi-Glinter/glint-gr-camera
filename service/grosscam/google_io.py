"""Google Drive and Sheets access.

Auth uses Application Default Credentials: on Cloud Run, the service's own service
account; locally, GOOGLE_APPLICATION_CREDENTIALS pointing at a key file. That service
account must be a member (Content manager) of the Lab shared drive.
"""

from __future__ import annotations

import io
import re
from dataclasses import dataclass

import google.auth
from googleapiclient.discovery import build
from googleapiclient.http import MediaIoBaseUpload

from .matching import SampleEntry

SCOPES = ["https://www.googleapis.com/auth/drive", "https://www.googleapis.com/auth/spreadsheets"]
FOLDER = "application/vnd.google-apps.folder"
SHEET = "application/vnd.google-apps.spreadsheet"
FALLBACK_LOG_NAME = "Grossing log (no study sheet)"

# One row per capture in the study sheet's "Grossing" tab. Columns A-D are as Misa specified.
HEADER = [
    "Capture #",            # A
    "Cassette text",        # B
    "Slide text",           # C
    "Container text",       # D
    "Barcode",              # E
    "Dictated ID",          # F
    "Sample ID",            # G
    "Match status",         # H
    "ID source",            # I
    "Tissue length (mm)",   # J
    "Tissue width (mm)",    # K
    "Tissue area (mm2)",    # L
    "Tissue pieces",        # M
    "Objects detected",     # N
    "Sample folder",        # O
    "Overview image",       # P
    "Annotated image",      # Q
    "Close-up images",      # R
    "Date/time",            # S
    "Project",              # T
    "Operator",             # U
    "Flags",                # V
]


def _q(s: str) -> str:
    return s.replace("\\", "\\\\").replace("'", "\\'")


@dataclass
class Uploaded:
    file_id: str
    link: str


class Google:
    def __init__(self, credentials=None):
        if credentials is None:
            credentials, _ = google.auth.default(scopes=SCOPES)
        self.drive = build("drive", "v3", credentials=credentials, cache_discovery=False)
        self.sheets = build("sheets", "v4", credentials=credentials, cache_discovery=False)

    # ---------- Drive ----------
    def _list(self, q: str, fields: str = "files(id,name,webViewLink,mimeType)") -> list[dict]:
        return self.drive.files().list(
            q=q, fields=fields, supportsAllDrives=True, includeItemsFromAllDrives=True, pageSize=100
        ).execute().get("files", [])

    def get_or_create_folder(self, parent_id: str, name: str) -> dict:
        found = self._list(f"'{parent_id}' in parents and name = '{_q(name)}' and mimeType = '{FOLDER}' and trashed = false")
        if found:
            return found[0]
        return self.drive.files().create(
            body={"name": name, "mimeType": FOLDER, "parents": [parent_id]},
            fields="id,name,webViewLink", supportsAllDrives=True,
        ).execute()

    def rename(self, file_id: str, name: str) -> None:
        self.drive.files().update(fileId=file_id, body={"name": name}, supportsAllDrives=True).execute()

    def upload_jpeg(self, folder_id: str, name: str, data: bytes) -> Uploaded:
        return self.upload_bytes(folder_id, name, data, "image/jpeg")

    def upload_bytes(self, folder_id: str, name: str, data: bytes, mimetype: str) -> Uploaded:
        media = MediaIoBaseUpload(io.BytesIO(data), mimetype=mimetype, resumable=False)
        f = self.drive.files().create(
            body={"name": name, "parents": [folder_id]}, media_body=media,
            fields="id,webViewLink", supportsAllDrives=True,
        ).execute()
        return Uploaded(f["id"], f["webViewLink"])

    # ---------- Study sheet ----------
    def find_study_sheet(self, lists_folder_id: str, project_id: str, ids_tab: str) -> str | None:
        """Google Sheet in the sample-lists folder whose name starts with the project ID.
        Prefers one that already has the standard IDs tab. (.xlsx files are ignored.)"""
        files = self._list(
            f"'{lists_folder_id}' in parents and mimeType = '{SHEET}' and name contains '{_q(project_id)}' and trashed = false"
        )
        files = [f for f in files if re.search(rf"(^|[^0-9]){re.escape(project_id)}([^0-9]|$)", f["name"])]
        for f in files:
            if ids_tab in self.tab_names(f["id"]):
                return f["id"]
        return files[0]["id"] if files else None

    def get_or_create_fallback_log(self, folder_id: str) -> str:
        found = self._list(f"'{folder_id}' in parents and name = '{FALLBACK_LOG_NAME}' and mimeType = '{SHEET}' and trashed = false")
        if found:
            return found[0]["id"]
        return self.drive.files().create(
            body={"name": FALLBACK_LOG_NAME, "mimeType": SHEET, "parents": [folder_id]},
            fields="id", supportsAllDrives=True,
        ).execute()["id"]

    def tab_names(self, sheet_id: str) -> list[str]:
        meta = self.sheets.spreadsheets().get(spreadsheetId=sheet_id, fields="sheets.properties.title").execute()
        return [s["properties"]["title"] for s in meta.get("sheets", [])]

    def read_entries(self, sheet_id: str, ids_tab: str) -> list[SampleEntry]:
        """Column A = Glint sample ID; any further columns = aliases (client IDs, animal IDs)."""
        if ids_tab not in self.tab_names(sheet_id):
            return []
        rows = self.sheets.spreadsheets().values().get(
            spreadsheetId=sheet_id, range=f"'{ids_tab}'!A2:Z"
        ).execute().get("values", [])
        return [SampleEntry(r[0].strip(), [a.strip() for a in r[1:] if a.strip()]) for r in rows if r and r[0].strip()]

    def ensure_tab(self, sheet_id: str, tab: str) -> None:
        if tab in self.tab_names(sheet_id):
            return
        self.sheets.spreadsheets().batchUpdate(
            spreadsheetId=sheet_id, body={"requests": [{"addSheet": {"properties": {"title": tab, "gridProperties": {"frozenRowCount": 1}}}}]}
        ).execute()
        self.sheets.spreadsheets().values().update(
            spreadsheetId=sheet_id, range=f"'{tab}'!A1", valueInputOption="RAW", body={"values": [HEADER]}
        ).execute()

    def next_capture_number(self, sheet_id: str, tab: str) -> int:
        col = self.sheets.spreadsheets().values().get(spreadsheetId=sheet_id, range=f"'{tab}'!A2:A").execute()
        nums = [int(r[0]) for r in col.get("values", []) if r and str(r[0]).isdigit()]
        return (max(nums) if nums else 0) + 1

    def append_row(self, sheet_id: str, tab: str, row: list) -> int:
        res = self.sheets.spreadsheets().values().append(
            spreadsheetId=sheet_id, range=f"'{tab}'!A1", valueInputOption="USER_ENTERED",
            insertDataOption="INSERT_ROWS", body={"values": [row]},
        ).execute()
        m = re.search(r"![A-Z]+(\d+)", res["updates"]["updatedRange"])
        return int(m.group(1)) if m else -1

    def update_row(self, sheet_id: str, tab: str, row_number: int, row: list) -> None:
        self.sheets.spreadsheets().values().update(
            spreadsheetId=sheet_id, range=f"'{tab}'!A{row_number}", valueInputOption="USER_ENTERED",
            body={"values": [row]},
        ).execute()
