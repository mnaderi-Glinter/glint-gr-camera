"""Print the four table calibration markers.

    python tools/make_markers.py --size-mm 40 --out markers.pdf

Prints one marker per A4/Letter page at exact physical size (print at 100%, no
"fit to page"). Stick them at the four corners of the grossing area: id 0 top-left,
1 top-right, 2 bottom-right, 3 bottom-left as the camera sees it. Then measure the
distances between marker CENTRES and set GR_MARKER_RECT_MM="width,height".
Laminate or cover with clear tape so they survive cleaning.
"""

from __future__ import annotations

import argparse

import cv2
import numpy as np
from PIL import Image, ImageDraw

DPI = 300


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--size-mm", type=float, default=40.0)
    ap.add_argument("--dict", default="DICT_4X4_50")
    ap.add_argument("--out", default="markers.pdf")
    a = ap.parse_args()

    px = int(round(a.size_mm / 25.4 * DPI))
    d = cv2.aruco.getPredefinedDictionary(getattr(cv2.aruco, a.dict))
    page_w, page_h = int(8.27 * DPI), int(11.0 * DPI)  # fits both A4 and Letter
    pages = []
    for mid, where in enumerate(["top-left", "top-right", "bottom-right", "bottom-left"]):
        marker = cv2.aruco.generateImageMarker(d, mid, px)
        page = Image.new("L", (page_w, page_h), 255)
        x, y = (page_w - px) // 2, (page_h - px) // 2
        page.paste(Image.fromarray(np.asarray(marker)), (x, y))
        draw = ImageDraw.Draw(page)
        draw.text((x, y + px + 40), f"Marker {mid} ({where}) - {a.size_mm:.0f} mm - print at 100%", fill=0)
        pages.append(page.convert("RGB"))
    pages[0].save(a.out, save_all=True, append_images=pages[1:], resolution=DPI)
    print(f"wrote {a.out}")


if __name__ == "__main__":
    main()
