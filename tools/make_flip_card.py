"""Print the two-sided Assist / Off flip card for the grossing assistant.

    python tools/make_flip_card.py --out flip-card.pdf

Page 1 = green "ASSIST" side (marker id 10), page 2 = red "OFF" side (marker id 11).
Print at 100% on A4/Letter, glue back to back (or print duplex), laminate. Stand it at the
edge of the work area facing the camera. Both sides use the DICT_4X4_50 dictionary, like
the table markers (ids 0-3), so the phone reads all of them with one detector.
"""

from __future__ import annotations

import argparse

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

DPI = 300
ASSIST_ID, OFF_ID = 10, 11


def mm(v: float) -> int:
    return int(round(v / 25.4 * DPI))


def font(size_mm: float) -> ImageFont.ImageFont:
    for name in ("DejaVuSans-Bold.ttf", "Arial Bold.ttf", "arialbd.ttf"):
        try:
            return ImageFont.truetype(name, mm(size_mm))
        except OSError:
            continue
    return ImageFont.load_default()


def side(marker_id: int, colour: tuple[int, int, int], word: str, symbol: str, marker_mm: float) -> Image.Image:
    w, h = int(8.27 * DPI), int(11.0 * DPI)  # fits A4 and Letter
    page = Image.new("RGB", (w, h), "white")
    d = ImageDraw.Draw(page)
    # Coloured panel with the word and symbol (for people).
    d.rectangle([mm(10), mm(10), w - mm(10), mm(150)], fill=colour)
    f_big, f_sym = font(32), font(60)
    d.text((w // 2, mm(48)), symbol, fill="white", font=f_sym, anchor="mm")
    d.text((w // 2, mm(118)), word, fill="white", font=f_big, anchor="mm")
    # Marker on a white quiet zone (for the camera).
    px = mm(marker_mm)
    dic = cv2.aruco.getPredefinedDictionary(cv2.aruco.DICT_4X4_50)
    marker = cv2.aruco.generateImageMarker(dic, marker_id, px)
    x, y = (w - px) // 2, mm(165)
    page.paste(Image.fromarray(np.asarray(marker)).convert("RGB"), (x, y))
    d.text((w // 2, y + px + mm(8)), f"Grossing assistant card: {word} (marker {marker_id}, {marker_mm:.0f} mm). Print at 100%.",
           fill="black", font=font(4), anchor="mm")
    return page


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--marker-mm", type=float, default=70.0)
    ap.add_argument("--out", default="flip-card.pdf")
    a = ap.parse_args()
    green = side(ASSIST_ID, (22, 150, 60), "ASSIST", "\u2713", a.marker_mm)
    red = side(OFF_ID, (200, 30, 30), "OFF", "\u2717", a.marker_mm)
    green.save(a.out, save_all=True, append_images=[red], resolution=DPI)
    print(f"wrote {a.out}")


if __name__ == "__main__":
    main()
