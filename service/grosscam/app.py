"""HTTP service the phone app talks to.

POST /v1/captures                      photo + project ID -> analyse, save to Drive, add sheet row
POST /v1/captures/{capture_id}/answer  what the person said ("G1-58 L", "yes", "skip")
"""

from __future__ import annotations

import json
import re
import uuid
from dataclasses import asdict, dataclass, field
from datetime import datetime
from zoneinfo import ZoneInfo

from fastapi import Depends, FastAPI, Form, Header, HTTPException, UploadFile

from .config import Settings, get_settings
from .google_io import Google, Uploaded
from .matching import MatchResult, SampleEntry, match_sample
from .pipeline import CaptureResult, run_capture, spoken_prompt

PROJECT_RE = re.compile(r"^\d{2}-\d{3}$")
TZ = ZoneInfo("America/Los_Angeles")

app = FastAPI(title="Glint grossing camera")


@dataclass
class CaptureState:
    project_id: str
    number: int
    sheet_id: str
    tab: str
    row_number: int
    folder_id: str
    folder_link: str
    folder_name: str
    entries: list[SampleEntry]
    result: CaptureResult
    operator: str
    timestamp: str
    files: dict[str, Uploaded] = field(default_factory=dict)
    answers: int = 0
    skipped: bool = False


# Prototype: in-memory, single instance. A restart only loses the ability to answer
# a pending voice prompt; everything already written to Drive/Sheets stays.
_STATE: dict[str, CaptureState] = {}
_google: Google | None = None


def google() -> Google:
    global _google
    if _google is None:
        _google = Google()
    return _google


def auth(x_api_key: str = Header(default=""), settings: Settings = Depends(get_settings)) -> Settings:
    if settings.service_token and x_api_key != settings.service_token:
        raise HTTPException(401, "bad API key")
    return settings


def _safe(name: str) -> str:
    return re.sub(r"[^A-Za-z0-9_\-. ]+", "-", name).strip() or "UNMATCHED"


def _folder_name(number: int, m: MatchResult) -> str:
    sid = m.sample_id if m.status in ("matched", "fuzzy") else "UNMATCHED"
    return f"{number:04d}_{_safe(sid)}"


def _row(s: CaptureState) -> list:
    r, m = s.result, s.result.match
    first = r.tissues[0] if r.tissues else None
    link = lambda key: s.files[key].link if key in s.files else ""  # noqa: E731
    closeups = [s.files[k].link for k in sorted(s.files) if k[:2] in ("02", "03", "04", "05")]
    return [
        s.number,
        " || ".join(r.reads["cassette"]),
        " || ".join(r.reads["slide"]),
        " || ".join(r.reads["container"]),
        " || ".join(r.reads["barcode"]),
        " || ".join(r.reads["dictated"]),
        m.sample_id,
        m.status + (f" ({', '.join(m.alternatives)})" if m.alternatives else ""),
        m.source,
        first.length_mm if first and first.length_mm is not None else "",
        first.width_mm if first and first.width_mm is not None else "",
        first.area_mm2 if first and first.area_mm2 is not None else "",
        len(r.tissues),
        r.objects_summary,
        s.folder_link,
        link("01_overview"),
        link("06_annotated"),
        "\n".join(closeups),
        s.timestamp,
        s.project_id,
        s.operator,
        "; ".join(r.flags + ([m.detail] if m.detail and m.status != "matched" else [])),
    ]


def _response(cid: str, s: CaptureState) -> dict:
    m = s.result.match
    needs = m.status != "matched" and not s.skipped and s.answers < 2
    return {
        "capture_id": cid,
        "capture_number": s.number,
        "sample_id": m.sample_id,
        "status": m.status,
        "source": m.source,
        "alternatives": m.alternatives,
        # Ask at most twice, and never after "skip".
        "needs_answer": needs,
        "say": spoken_prompt(s.result, final=not needs),
        "tissues": [asdict(t) for t in s.result.tissues],
        "flags": s.result.flags,
        "folder": s.folder_link,
    }


@app.get("/health")
def health() -> dict:
    return {"ok": True}


@app.post("/v1/captures")
async def create_capture(
    image: UploadFile,
    project_id: str = Form(...),
    operator: str = Form(""),
    dictated: str = Form(""),
    settings: Settings = Depends(auth),
) -> dict:
    project_id = project_id.strip()
    if not PROJECT_RE.match(project_id):
        raise HTTPException(400, "project_id must look like 26-101")
    data = await image.read()
    g = google()

    sheet_id = g.find_study_sheet(settings.sample_lists_folder_id, project_id, settings.ids_tab)
    entries = g.read_entries(sheet_id, settings.ids_tab) if sheet_id else []
    if not sheet_id:
        sheet_id = g.get_or_create_fallback_log(settings.images_folder_id)
    g.ensure_tab(sheet_id, settings.grossing_tab)

    result = run_capture(data, entries, settings, dictated=dictated)
    if not entries:
        result.flags.append(f"no '{settings.ids_tab}' tab found for {project_id}")

    number = g.next_capture_number(sheet_id, settings.grossing_tab)
    project_folder = g.get_or_create_folder(settings.images_folder_id, project_id)
    fname = _folder_name(number, result.match)
    folder = g.get_or_create_folder(project_folder["id"], fname)

    state = CaptureState(
        project_id, number, sheet_id, settings.grossing_tab, -1, folder["id"], folder["webViewLink"], fname,
        entries, result, operator, datetime.now(TZ).strftime("%Y-%m-%d %H:%M:%S"),
    )
    for suffix, jpg in result.images.items():
        state.files[suffix] = g.upload_jpeg(folder["id"], f"{fname}_{suffix}.jpg", jpg)
    sidecar = json.dumps(
        {"reads": result.reads, "match": asdict(result.match),
         "tissues": [asdict(t) for t in result.tissues], "flags": result.flags,
         "scene": result.scene.model_dump() if result.scene else None,
         "calibration_error_mm": result.calibration_error_mm}, indent=1
    ).encode()
    g.upload_bytes(folder["id"], f"{fname}_analysis.json", sidecar, "application/json")

    state.row_number = g.append_row(sheet_id, settings.grossing_tab, _row(state))
    cid = uuid.uuid4().hex[:12]
    _STATE[cid] = state
    return _response(cid, state)


YES = {"yes", "yeah", "yep", "correct", "confirm", "right"}
SKIP = {"skip", "next", "cancel", "no id"}


@app.post("/v1/captures/{capture_id}/answer")
def answer(capture_id: str, text: str = Form(...), settings: Settings = Depends(auth)) -> dict:
    s = _STATE.get(capture_id)
    if not s:
        raise HTTPException(404, "unknown or expired capture")
    said = text.strip()
    s.answers += 1
    m = s.result.match
    if said.lower() in YES and m.status == "fuzzy":
        s.result.match = MatchResult("matched", m.sample_id, m.source, m.score, detail="confirmed by voice")
    elif said.lower() in SKIP:
        s.skipped = True
        s.result.flags.append("ID skipped by operator")
    else:
        s.result.reads["dictated"] = [said]
        new = match_sample(s.result.reads, s.entries)
        if new.status == "unmatched" and said:
            new = MatchResult("unmatched", said.upper(), "dictated", 0, detail="dictated ID not in sample list")
        s.result.match = new

    g = google()
    new_name = _folder_name(s.number, s.result.match)
    if new_name != s.folder_name:
        g.rename(s.folder_id, new_name)
        for suffix, up in s.files.items():
            g.rename(up.file_id, f"{new_name}_{suffix}.jpg")
        s.folder_name = new_name
    g.update_row(s.sheet_id, s.tab, s.row_number, _row(s))
    return _response(capture_id, s)
