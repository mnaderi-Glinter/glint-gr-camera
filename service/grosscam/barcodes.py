"""Decode 1D/2D barcodes (QR, Data Matrix, Code 128...) locally. Free and exact when it works."""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import zxingcpp


@dataclass
class Barcode:
    text: str
    format: str
    box: list[int]  # [x_min, y_min, x_max, y_max] in image pixels


def decode_barcodes(rgb: np.ndarray) -> list[Barcode]:
    found: dict[str, Barcode] = {}
    for result in zxingcpp.read_barcodes(rgb):
        if not result.valid or not result.text:
            continue
        p = result.position
        xs = [p.top_left.x, p.top_right.x, p.bottom_right.x, p.bottom_left.x]
        ys = [p.top_left.y, p.top_right.y, p.bottom_right.y, p.bottom_left.y]
        found.setdefault(
            result.text,
            Barcode(text=result.text, format=str(result.format), box=[min(xs), min(ys), max(xs), max(ys)]),
        )
    return list(found.values())
