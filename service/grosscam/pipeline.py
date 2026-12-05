"""One capture: photo in -> objects, label text, sample ID match, tissue sizes, image crops out.

No Google calls here, so it can run offline on test photos (see cli.py).
"""

from __future__ import annotations

import io
from dataclasses import dataclass, field

import cv2
import numpy as np
from PIL import Image, ImageOps

from . import measure
from .barcodes import decode_barcodes
from .config import Settings
from .matching import MatchResult, SampleEntry, match_sample
from .vision import DetectedObject, SceneAnalysis, VisionError, analyze_scene

LABELLED = ("cassette", "slide", "container")
COLOURS = {  # BGR
    "tissue": (60, 60, 230), "container": (230, 160, 30), "cassette": (40, 180, 40),
    "slide": (200, 60, 200), "hand": (150, 150, 150), "scalpel": (0, 200, 255),
    "barcode": (0, 0, 0), "ruler": (120, 120, 0), "other": (180, 180, 180),
}


@dataclass
class TissueRow:
    index: int
    length_mm: float | None
    width_mm: float | None
    area_mm2: float | None


@dataclass
class CaptureResult:
    reads: dict[str, list[str]]
    match: MatchResult
    scene: SceneAnalysis | None
    tissues: list[TissueRow]
    calibrated: bool
    calibration_error_mm: float | None
    flags: list[str]
    images: dict[str, bytes] = field(default_factory=dict)  # suffix -> JPEG bytes

    @property
    def objects_summary(self) -> str:
        if not self.scene:
            return ""
        counts: dict[str, int] = {}
        for o in self.scene.objects:
            counts[o.type] = counts.get(o.type, 0) + 1
        return ", ".join(f"{k} x{v}" if v > 1 else k for k, v in sorted(counts.items()))


def _jpeg(bgr: np.ndarray, quality: int = 92) -> bytes:
    ok, buf = cv2.imencode(".jpg", bgr, [cv2.IMWRITE_JPEG_QUALITY, quality])
    assert ok
    return buf.tobytes()


def _crop(bgr: np.ndarray, box: list[int], pad_frac: float = 0.15) -> np.ndarray | None:
    x0, y0, x1, y1 = box
    if x1 - x0 < 8 or y1 - y0 < 8:
        return None
    px, py = int((x1 - x0) * pad_frac), int((y1 - y0) * pad_frac)
    h, w = bgr.shape[:2]
    return bgr[max(0, y0 - py) : min(h, y1 + py), max(0, x0 - px) : min(w, x1 + px)]


def load_image(data: bytes) -> tuple[Image.Image, np.ndarray]:
    pil = ImageOps.exif_transpose(Image.open(io.BytesIO(data))).convert("RGB")
    rgb = np.asarray(pil)
    return pil, cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)


def run_capture(
    image_bytes: bytes,
    entries: list[SampleEntry],
    settings: Settings,
    dictated: str = "",
    scene: SceneAnalysis | None = None,
) -> CaptureResult:
    pil, bgr = load_image(image_bytes)
    rgb = np.asarray(pil)
    flags: list[str] = []

    if scene is None and settings.ai_enabled:
        try:
            scene = analyze_scene(pil, settings)
        except VisionError as e:
            flags.append(f"AI analysis failed: {e}")

    reads: dict[str, list[str]] = {k: [] for k in ("barcode", "slide", "cassette", "container", "dictated")}
    for bc in decode_barcodes(rgb):
        reads["barcode"].append(bc.text)
    if scene:
        for o in scene.objects:
            if o.type in LABELLED and o.text:
                reads[o.type].append(o.text)
            elif o.type == "barcode" and o.text:
                reads["barcode"].append(o.text)
        flags += scene.image_issues
        if scene.tissue_obstructed:
            flags.append("tissue partly covered by hand or tool")
    if dictated:
        reads["dictated"].append(dictated)

    result = match_sample(reads, entries)

    # Measurement
    cal = measure.find_calibration(cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY), settings.calibration)
    tissues: list[TissueRow] = []
    annotated = bgr.copy()
    tissue_objs = [o for o in (scene.objects if scene else []) if o.type == "tissue"]
    if not cal:
        flags.append("calibration markers not found; no size measurement")
    elif cal.reprojection_error_mm > 2:
        flags.append(f"calibration error {cal.reprojection_error_mm:.1f} mm")
    for i, o in enumerate(tissue_objs, 1):
        m = measure.measure_tissue(bgr, o.box, cal) if cal else None
        tissues.append(TissueRow(i, m.length_mm if m else None, m.width_mm if m else None, m.area_mm2 if m else None))
        if m is not None:
            cv2.drawContours(annotated, [m.contour_image_px], -1, COLOURS["tissue"], 3)
            cv2.putText(annotated, f"T{i}: {m.length_mm:.0f} x {m.width_mm:.0f} mm",
                        (o.box[0], max(30, o.box[1] - 10)), cv2.FONT_HERSHEY_SIMPLEX, 1.2, COLOURS["tissue"], 3)

    # Annotated overview + crops
    images: dict[str, bytes] = {"01_overview": _jpeg(bgr)}
    for o in scene.objects if scene else []:
        x0, y0, x1, y1 = o.box
        cv2.rectangle(annotated, (x0, y0), (x1, y1), COLOURS.get(o.type, (255, 255, 255)), 2)
        if o.type != "tissue":
            cv2.putText(annotated, o.type, (x0, max(25, y0 - 8)), cv2.FONT_HERSHEY_SIMPLEX, 0.9,
                        COLOURS.get(o.type, (255, 255, 255)), 2)
    order = {"tissue": "02", "cassette": "03", "slide": "04", "container": "05"}
    counters: dict[str, int] = {}
    for o in scene.objects if scene else []:
        if o.type not in order:
            continue
        crop = _crop(bgr, o.box)
        if crop is None:
            continue
        counters[o.type] = counters.get(o.type, 0) + 1
        suffix = f"{order[o.type]}_{o.type}" + (f"{counters[o.type]}" if counters[o.type] > 1 else "")
        images[suffix] = _jpeg(crop)
    images["06_annotated"] = _jpeg(annotated, 85)

    return CaptureResult(
        reads=reads, match=result, scene=scene, tissues=tissues, calibrated=cal is not None,
        calibration_error_mm=cal.reprojection_error_mm if cal else None, flags=flags, images=images,
    )


def spoken_prompt(r: CaptureResult, final: bool = False) -> str:
    """What the phone should say back to the person at the table."""
    m = r.match
    size = ""
    if r.tissues and r.tissues[0].length_mm:
        t = r.tissues[0]
        size = f" Tissue {t.length_mm:.0f} by {t.width_mm:.0f} millimetres."
    if m.status == "matched":
        return f"Saved sample {m.sample_id}.{size}"
    if final:
        guess = f" Best guess {m.sample_id}." if m.sample_id else ""
        return f"Saved without a confirmed sample ID.{guess} It is flagged in the sheet."
    if m.status == "fuzzy":
        return f"I think this is {m.sample_id}. Say yes to confirm, or say the sample ID."
    if m.status == "conflict":
        return f"Labels disagree: {m.sample_id} and {', '.join(m.alternatives)}. Please say the correct sample ID."
    if m.status == "ambiguous":
        return f"It could be {' or '.join(m.alternatives[:3])}. Please say the sample ID."
    return "I can't find a matching sample ID. Say the sample ID, or say skip."
