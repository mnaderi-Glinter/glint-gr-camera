"""Scene understanding with Claude: which objects are on the table and what text is on each.

Claude only *reads and locates*. Sample-ID matching and size measurement are done in
plain code (matching.py, measure.py) so they are deterministic and auditable.
"""

from __future__ import annotations

import base64
import io
import math
from typing import Literal

import anthropic
from PIL import Image
from pydantic import BaseModel, Field

from .config import Settings

ObjectType = Literal[
    "tissue", "container", "cassette", "slide", "hand", "scalpel", "barcode", "ruler", "other"
]

# Claude 4.7+ high-resolution image tier (see vision-coordinates guidance).
MAX_EDGE = 2576
MAX_VISUAL_TOKENS = 4784


class DetectedObject(BaseModel):
    type: ObjectType
    box: list[int] = Field(
        description="Bounding box in pixels of the image as sent: [x_min, y_min, x_max, y_max]."
    )
    text: str = Field(
        default="",
        description="All legible text on this object, verbatim, lines joined with ' | '. Empty if none.",
    )
    text_legibility: Literal["clear", "partial", "illegible", "none"] = "none"
    note: str = Field(default="", description="Short note, e.g. 'handwritten', 'lid', 'two pieces'.")


class SceneAnalysis(BaseModel):
    objects: list[DetectedObject]
    tissue_pieces: int = Field(description="Number of separate tissue pieces visible.")
    tissue_obstructed: bool = Field(description="True if a hand or tool covers part of the tissue.")
    image_issues: list[str] = Field(
        default_factory=list, description="e.g. 'blurry', 'glare on label', 'label cut off'."
    )
    tissue_description: str = Field(
        default="",
        description="One neutral sentence on gross appearance (colour, shape). No diagnosis.",
    )


PROMPT = """This is an overhead photo of a histology grossing table in a pathology lab.

Find every one of these objects and give its bounding box in pixels of this image:
- tissue: each separate piece of tissue (one entry per piece)
- container: specimen jar, tube or bag (fixative container)
- cassette: plastic tissue cassette
- slide: glass microscope slide
- hand: gloved or bare hand
- scalpel: scalpel, blade, knife, forceps or scissors
- barcode: any 1D/2D barcode or QR code not already inside another object's box
- ruler: ruler or printed scale marks

For each container, cassette, slide and barcode, transcribe ALL legible text exactly as printed
or handwritten, character by character (keep dashes, underscores and letter case). Do not guess
or complete partially hidden text; mark it as 'partial' instead. Labels may be small, rotated
or upside down.

Ignore the square black-and-white calibration markers at the table corners."""


def resized_size(width: int, height: int, max_edge: int = MAX_EDGE, max_tokens: int = MAX_VISUAL_TOKENS) -> tuple[int, int]:
    """Largest aspect-preserving size Claude would process without downscaling."""

    def fits(w: int, h: int) -> bool:
        return (
            math.ceil(w / 28) * 28 <= max_edge
            and math.ceil(h / 28) * 28 <= max_edge
            and math.ceil(w / 28) * math.ceil(h / 28) <= max_tokens
        )

    if fits(width, height):
        return width, height
    if height > width:
        h, w = resized_size(height, width, max_edge, max_tokens)
        return w, h
    aspect = width / height
    lo, hi = 1, width
    while lo + 1 < hi:
        mid = (lo + hi) // 2
        if fits(mid, max(round(mid / aspect), 1)):
            lo = mid
        else:
            hi = mid
    return lo, max(round(lo / aspect), 1)


def _prepare(image: Image.Image) -> tuple[str, float, float]:
    """Resize to what Claude processes natively; return base64 JPEG and scale factors back."""
    w, h = image.size
    rw, rh = resized_size(w, h)
    small = image.convert("RGB").resize((rw, rh), Image.LANCZOS) if (rw, rh) != (w, h) else image.convert("RGB")
    buf = io.BytesIO()
    small.save(buf, format="JPEG", quality=90)
    return base64.standard_b64encode(buf.getvalue()).decode(), w / rw, h / rh


class VisionError(RuntimeError):
    pass


def analyze_scene(image: Image.Image, settings: Settings, client: anthropic.Anthropic | None = None) -> SceneAnalysis:
    """Ask Claude for objects + text. Boxes are returned in ORIGINAL image pixels."""
    client = client or anthropic.Anthropic()
    data, sx, sy = _prepare(image)

    response = client.beta.messages.parse(
        model=settings.claude_model,
        max_tokens=16000,
        betas=["server-side-fallback-2026-07-01"],
        fallbacks="default",
        output_config={"effort": settings.claude_effort},
        output_format=SceneAnalysis,
        messages=[
            {
                "role": "user",
                "content": [
                    {"type": "image", "source": {"type": "base64", "media_type": "image/jpeg", "data": data}},
                    {"type": "text", "text": PROMPT},
                ],
            }
        ],
    )

    if response.stop_reason == "refusal":
        raise VisionError(f"Claude declined the image: {response.stop_details}")
    if response.stop_reason == "max_tokens" or response.parsed_output is None:
        raise VisionError(f"No structured result (stop_reason={response.stop_reason})")

    scene: SceneAnalysis = response.parsed_output
    rw, rh = round(image.size[0] / sx), round(image.size[1] / sy)
    for obj in scene.objects:
        if len(obj.box) != 4:
            obj.box = [0, 0, 0, 0]
            continue
        x0, y0, x1, y1 = obj.box
        x0, x1 = sorted((min(max(x0, 0), rw), min(max(x1, 0), rw)))
        y0, y1 = sorted((min(max(y0, 0), rh), min(max(y1, 0), rh)))
        obj.box = [round(x0 * sx), round(y0 * sy), round(x1 * sx), round(y1 * sy)]
    return scene
