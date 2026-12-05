from dataclasses import replace

import cv2
import pytest

from grosscam import measure
from grosscam.config import Settings, TableCalibration
from grosscam.matching import SampleEntry
from grosscam.pipeline import run_capture
from grosscam.vision import DetectedObject, SceneAnalysis

from .synth import RECT_H, RECT_W, make_photo

TABLE = TableCalibration(width_mm=RECT_W, height_mm=RECT_H)


@pytest.mark.parametrize("L,W,angle", [(30, 18, 25), (12, 6, 80), (55, 25, 0)])
def test_measures_known_ellipse_within_1mm(L, W, angle):
    photo, box = make_photo(L, W, angle)
    cal = measure.find_calibration(cv2.cvtColor(photo, cv2.COLOR_BGR2GRAY), TABLE)
    assert cal is not None and cal.reprojection_error_mm < 0.5
    m = measure.measure_tissue(photo, box, cal)
    assert m is not None
    assert abs(m.length_mm - L) <= 1.0, m
    assert abs(m.width_mm - W) <= 1.0, m


def test_no_markers_means_no_calibration():
    photo, _ = make_photo()
    photo[:] = 200
    assert measure.find_calibration(cv2.cvtColor(photo, cv2.COLOR_BGR2GRAY), TABLE) is None


def test_pipeline_end_to_end_with_given_scene():
    photo, box = make_photo(30, 18, 25)
    ok, jpg = cv2.imencode(".jpg", photo, [cv2.IMWRITE_JPEG_QUALITY, 95])
    scene = SceneAnalysis(
        objects=[
            DetectedObject(type="tissue", box=box),
            DetectedObject(type="cassette", box=[10, 10, 200, 120], text="26-436 TYR | G1-58_L", text_legibility="clear"),
        ],
        tissue_pieces=1,
        tissue_obstructed=False,
    )
    settings = replace(Settings(), ai_enabled=False, calibration=TABLE)
    r = run_capture(jpg.tobytes(), [SampleEntry("26-436_G1-58_L", ["G1-58_L"])], settings, scene=scene)
    assert r.match.status == "matched"
    assert r.calibrated
    assert abs(r.tissues[0].length_mm - 30) <= 1.0
    assert {"01_overview", "02_tissue", "03_cassette", "06_annotated"} <= set(r.images)
