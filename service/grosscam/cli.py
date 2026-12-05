"""Run the analysis on photos from disk, without Google. For testing and tuning.

    python -m grosscam.cli photo.jpg [more.jpg ...] --ids ids.csv --out out/ [--no-ai]

ids.csv: one sample per line, Glint ID first, optional aliases after commas.
"""

from __future__ import annotations

import argparse
import csv
import json
from dataclasses import asdict, replace
from pathlib import Path

from .config import get_settings
from .matching import SampleEntry
from .pipeline import run_capture, spoken_prompt


def load_ids(path: str | None) -> list[SampleEntry]:
    if not path:
        return []
    with open(path, newline="") as f:
        return [SampleEntry(r[0].strip(), [a.strip() for a in r[1:] if a.strip()]) for r in csv.reader(f) if r and r[0].strip()]


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("photos", nargs="+")
    ap.add_argument("--ids")
    ap.add_argument("--out", default="out")
    ap.add_argument("--no-ai", action="store_true")
    ap.add_argument("--dictated", default="")
    a = ap.parse_args()

    settings = get_settings()
    if a.no_ai:
        settings = replace(settings, ai_enabled=False)
    entries = load_ids(a.ids)
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)

    for p in a.photos:
        r = run_capture(Path(p).read_bytes(), entries, settings, dictated=a.dictated)
        stem = Path(p).stem
        for suffix, jpg in r.images.items():
            (out / f"{stem}_{suffix}.jpg").write_bytes(jpg)
        report = {
            "photo": p,
            "match": asdict(r.match),
            "reads": r.reads,
            "tissues": [asdict(t) for t in r.tissues],
            "objects": r.objects_summary,
            "calibrated": r.calibrated,
            "calibration_error_mm": r.calibration_error_mm,
            "flags": r.flags,
            "say": spoken_prompt(r),
        }
        (out / f"{stem}_report.json").write_text(json.dumps(report, indent=2))
        print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
