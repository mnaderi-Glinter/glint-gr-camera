"""Tissue size in millimetres from table calibration markers.

Four printed ArUco markers at known positions give a homography from the photo to a
flat, top-down view in millimetres. This also cancels small phone movements.
Each tissue piece is segmented inside its (Claude-provided) box by colour contrast
against the local table background, then measured with a minimum-area rectangle.
"""

from __future__ import annotations

from dataclasses import dataclass

import cv2
import numpy as np

from .config import TableCalibration


@dataclass
class Calibration:
    homography: np.ndarray  # image px -> top-down px (px_per_mm scale)
    px_per_mm: float
    out_size: tuple[int, int]
    reprojection_error_mm: float


@dataclass
class TissueMeasurement:
    length_mm: float
    width_mm: float
    area_mm2: float
    contour_image_px: np.ndarray  # contour in original image coordinates, for drawing


def find_calibration(gray: np.ndarray, table: TableCalibration) -> Calibration | None:
    """Locate the 4 corner markers. Returns None if any is missing."""
    dictionary = cv2.aruco.getPredefinedDictionary(getattr(cv2.aruco, table.aruco_dict))
    params = cv2.aruco.DetectorParameters()
    params.cornerRefinementMethod = cv2.aruco.CORNER_REFINE_SUBPIX
    detector = cv2.aruco.ArucoDetector(dictionary, params)
    corners, ids, _ = detector.detectMarkers(gray)
    if ids is None:
        return None
    centres = {int(i): c.reshape(4, 2).mean(axis=0) for c, i in zip(corners, ids.flatten())}
    if not all(m in centres for m in table.marker_ids):
        return None

    s = table.px_per_mm
    w, h = table.width_mm, table.height_mm
    src = np.array([centres[m] for m in table.marker_ids], dtype=np.float32)
    dst = np.array([[0, 0], [w * s, 0], [w * s, h * s], [0, h * s]], dtype=np.float32)
    H, _ = cv2.findHomography(src, dst)
    if H is None:
        return None
    proj = cv2.perspectiveTransform(src.reshape(-1, 1, 2), H).reshape(-1, 2)
    err = float(np.abs(proj - dst).max() / s)
    return Calibration(H, s, (int(round(w * s)), int(round(h * s))), err)


def _box_to_topdown(box: list[int], cal: Calibration) -> tuple[int, int, int, int]:
    x0, y0, x1, y1 = box
    pts = np.array([[x0, y0], [x1, y0], [x1, y1], [x0, y1]], dtype=np.float32).reshape(-1, 1, 2)
    t = cv2.perspectiveTransform(pts, cal.homography).reshape(-1, 2)
    W, H = cal.out_size
    return (
        int(max(0, t[:, 0].min())),
        int(max(0, t[:, 1].min())),
        int(min(W, t[:, 0].max())),
        int(min(H, t[:, 1].max())),
    )


def measure_tissue(
    bgr: np.ndarray, box: list[int], cal: Calibration, pad_mm: float = 8.0
) -> TissueMeasurement | None:
    """Segment the tissue inside `box` (image px) and measure it in the top-down view."""
    W, H = cal.out_size
    top = cv2.warpPerspective(bgr, cal.homography, (W, H))
    x0, y0, x1, y1 = _box_to_topdown(box, cal)
    pad = int(pad_mm * cal.px_per_mm)
    X0, Y0, X1, Y1 = max(0, x0 - pad), max(0, y0 - pad), min(W, x1 + pad), min(H, y1 + pad)
    if X1 - X0 < 4 or Y1 - Y0 < 4:
        return None
    roi = top[Y0:Y1, X0:X1]

    # Background colour = median of the padded border ring (table surface around the tissue).
    lab = cv2.cvtColor(roi, cv2.COLOR_BGR2LAB).astype(np.float32)
    ring = np.ones(roi.shape[:2], bool)
    ring[pad : roi.shape[0] - pad, pad : roi.shape[1] - pad] = False
    if ring.sum() < 20:
        ring[:] = True
    bg = np.median(lab[ring], axis=0)
    dist = np.linalg.norm(lab - bg, axis=2)
    dist = cv2.GaussianBlur(dist, (5, 5), 0)
    d8 = cv2.normalize(dist, None, 0, 255, cv2.NORM_MINMAX).astype(np.uint8)
    _, mask = cv2.threshold(d8, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    k = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5))
    mask = cv2.morphologyEx(mask, cv2.MORPH_OPEN, k)
    mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, k, iterations=2)

    # Only keep blobs that overlap the original (unpadded) box.
    inner = np.zeros_like(mask)
    inner[y0 - Y0 : y1 - Y0, x0 - X0 : x1 - X0] = 255
    contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    contours = [c for c in contours if cv2.countNonZero(cv2.bitwise_and(inner, cv2.drawContours(np.zeros_like(mask), [c], -1, 255, -1))) > 0]
    if not contours:
        return None
    c = max(contours, key=cv2.contourArea)
    (_, _), (rw, rh), _ = cv2.minAreaRect(c)
    s = cal.px_per_mm
    length, width = max(rw, rh) / s, min(rw, rh) / s
    area = cv2.contourArea(c) / (s * s)

    # Contour back to original image coordinates for the annotated output.
    c_top = (c.reshape(-1, 2) + [X0, Y0]).astype(np.float32).reshape(-1, 1, 2)
    c_img = cv2.perspectiveTransform(c_top, np.linalg.inv(cal.homography)).astype(np.int32)
    return TissueMeasurement(round(length, 1), round(width, 1), round(area, 1), c_img)
