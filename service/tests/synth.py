"""Synthetic table photo: 4 ArUco markers at known mm positions, a tissue ellipse of known size,
seen through a mild perspective tilt (phone not perfectly level)."""

from __future__ import annotations

import cv2
import numpy as np

RECT_W, RECT_H = 400.0, 300.0  # marker-centre rectangle, mm
MARKER_MM = 40.0
PX_PER_MM = 6.0


def make_photo(tissue_len_mm=30.0, tissue_w_mm=18.0, angle_deg=25.0, centre_mm=(200.0, 150.0)):
    margin = 60
    W = int((RECT_W + 2 * margin) * PX_PER_MM)
    H = int((RECT_H + 2 * margin) * PX_PER_MM)
    table = np.full((H, W, 3), (205, 210, 200), np.uint8)  # pale grey-green table
    rng = np.random.default_rng(0)
    table = np.clip(table.astype(int) + rng.normal(0, 4, table.shape), 0, 255).astype(np.uint8)

    d = cv2.aruco.getPredefinedDictionary(cv2.aruco.DICT_4X4_50)
    mpx = int(MARKER_MM * PX_PER_MM)
    centres = [(0, 0), (RECT_W, 0), (RECT_W, RECT_H), (0, RECT_H)]
    for mid, (cx, cy) in enumerate(centres):
        m = cv2.aruco.generateImageMarker(d, mid, mpx)
        x = int((cx + margin) * PX_PER_MM - mpx / 2)
        y = int((cy + margin) * PX_PER_MM - mpx / 2)
        border = 20
        table[y - border : y + mpx + border, x - border : x + mpx + border] = 255
        table[y : y + mpx, x : x + mpx] = cv2.cvtColor(m, cv2.COLOR_GRAY2BGR)

    cx, cy = ((centre_mm[0] + margin) * PX_PER_MM, (centre_mm[1] + margin) * PX_PER_MM)
    axes = (int(tissue_len_mm / 2 * PX_PER_MM), int(tissue_w_mm / 2 * PX_PER_MM))
    cv2.ellipse(table, (int(cx), int(cy)), axes, angle_deg, 0, 360, (70, 60, 150), -1)  # pink-brown tissue

    # Mild perspective tilt.
    src = np.float32([[0, 0], [W, 0], [W, H], [0, H]])
    dst = np.float32([[40, 30], [W - 10, 0], [W - 50, H - 20], [0, H - 40]])
    P = cv2.getPerspectiveTransform(src, dst)
    photo = cv2.warpPerspective(table, P, (W, H), borderValue=(205, 210, 200))

    # Tissue bounding box in photo pixels (what Claude would return).
    pts = cv2.ellipse2Poly((int(cx), int(cy)), axes, int(angle_deg), 0, 360, 5).astype(np.float32)
    pp = cv2.perspectiveTransform(pts.reshape(-1, 1, 2), P).reshape(-1, 2)
    box = [int(pp[:, 0].min()) - 15, int(pp[:, 1].min()) - 15, int(pp[:, 0].max()) + 15, int(pp[:, 1].max()) + 15]
    return photo, box
