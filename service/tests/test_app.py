"""API wiring with an in-memory fake of Drive/Sheets and a canned AI scene."""

import itertools

import cv2
from fastapi.testclient import TestClient

from grosscam import app as app_mod
from grosscam import pipeline
from grosscam.google_io import Uploaded
from grosscam.matching import SampleEntry
from grosscam.vision import DetectedObject, SceneAnalysis

from .synth import RECT_H, RECT_W, make_photo


class FakeGoogle:
    def __init__(self):
        self.ids = itertools.count(1)
        self.names, self.rows, self.tabs = {}, {}, {"sheet1": ["Glint IDs"]}

    def find_study_sheet(self, folder, project, tab):
        return "sheet1" if project == "26-436" else None

    def read_entries(self, sheet, tab):
        return [SampleEntry("26-436_G1-58_L", ["G1-58_L"]), SampleEntry("26-436_G2-61_L", ["G2-61_L"])]

    def get_or_create_fallback_log(self, folder):
        return "fallback"

    def ensure_tab(self, sheet, tab):
        self.tabs.setdefault(sheet, []).append(tab)

    def next_capture_number(self, sheet, tab):
        return len(self.rows) + 1

    def get_or_create_folder(self, parent, name):
        i = f"f{next(self.ids)}"
        self.names[i] = name
        return {"id": i, "webViewLink": f"https://drive/{i}"}

    def upload_jpeg(self, folder, name, data):
        return self.upload_bytes(folder, name, data, "image/jpeg")

    def upload_bytes(self, folder, name, data, mime):
        i = f"u{next(self.ids)}"
        self.names[i] = name
        return Uploaded(i, f"https://drive/{i}")

    def rename(self, fid, name):
        self.names[fid] = name

    def append_row(self, sheet, tab, row):
        n = len(self.rows) + 2
        self.rows[n] = row
        return n

    def update_row(self, sheet, tab, n, row):
        self.rows[n] = row


def _setup(monkeypatch, cassette_text):
    photo, box = make_photo(30, 18, 25)
    jpg = cv2.imencode(".jpg", photo)[1].tobytes()
    scene = SceneAnalysis(
        objects=[DetectedObject(type="tissue", box=box),
                 DetectedObject(type="cassette", box=[5, 5, 200, 100], text=cassette_text)],
        tissue_pieces=1, tissue_obstructed=False)
    monkeypatch.setattr(pipeline, "analyze_scene", lambda img, s: scene)
    monkeypatch.setenv("GR_MARKER_RECT_MM", f"{RECT_W},{RECT_H}")
    fake = FakeGoogle()
    monkeypatch.setattr(app_mod, "_google", fake)
    return TestClient(app_mod.app), jpg, fake


def test_matched_capture_writes_row(monkeypatch):
    client, jpg, fake = _setup(monkeypatch, "26-436 TYR G1-58_L")
    r = client.post("/v1/captures", data={"project_id": "26-436"}, files={"image": ("p.jpg", jpg, "image/jpeg")})
    assert r.status_code == 200, r.text
    j = r.json()
    assert j["status"] == "matched" and j["sample_id"] == "26-436_G1-58_L" and not j["needs_answer"]
    row = fake.rows[2]
    assert row[0] == 1 and row[6] == "26-436_G1-58_L" and abs(row[9] - 30) <= 1
    assert "0001_26-436_G1-58_L" in fake.names.values()


def test_unmatched_then_dictated(monkeypatch):
    client, jpg, fake = _setup(monkeypatch, "illegible")
    j = client.post("/v1/captures", data={"project_id": "26-436"}, files={"image": ("p.jpg", jpg, "image/jpeg")}).json()
    assert j["status"] == "unmatched" and "Say the sample ID" in j["say"]
    a = client.post(f"/v1/captures/{j['capture_id']}/answer", data={"text": "G2 dash 61 L"}).json()
    assert a["status"] == "matched" and a["sample_id"] == "26-436_G2-61_L"
    assert fake.rows[2][6] == "26-436_G2-61_L" and fake.rows[2][5] == "G2 dash 61 L"
    assert "0001_26-436_G2-61_L" in fake.names.values()
    assert any(n.startswith("0001_26-436_G2-61_L_01_overview") for n in fake.names.values())


def test_bad_project_id(monkeypatch):
    client, jpg, _ = _setup(monkeypatch, "")
    r = client.post("/v1/captures", data={"project_id": "abc"}, files={"image": ("p.jpg", jpg, "image/jpeg")})
    assert r.status_code == 400


def test_skip_ends_the_dialog(monkeypatch):
    client, jpg, fake = _setup(monkeypatch, "illegible")
    j = client.post("/v1/captures", data={"project_id": "26-436"}, files={"image": ("p.jpg", jpg, "image/jpeg")}).json()
    a = client.post(f"/v1/captures/{j['capture_id']}/answer", data={"text": "skip"}).json()
    assert a["needs_answer"] is False and "flagged" in a["say"]
    assert "skipped" in fake.rows[2][21]
