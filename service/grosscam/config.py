"""Settings, read from environment variables so nothing secret lives in the repo."""

from __future__ import annotations

import os
from dataclasses import dataclass, field


def _env(name: str, default: str = "") -> str:
    return os.environ.get(name, default).strip()


@dataclass(frozen=True)
class TableCalibration:
    """Where the four printed ArUco markers sit on the table, in millimetres.

    Marker centres form a rectangle: id 0 top-left, 1 top-right, 2 bottom-right,
    3 bottom-left (as seen from the camera). Measure the real distances after
    sticking the markers down and set GR_MARKER_RECT_MM="width,height".
    """

    width_mm: float = 400.0
    height_mm: float = 300.0
    aruco_dict: str = "DICT_4X4_50"
    marker_ids: tuple[int, int, int, int] = (0, 1, 2, 3)
    px_per_mm: float = 4.0  # resolution of the flattened top-down image


@dataclass(frozen=True)
class Settings:
    # Claude. Use an API key from Glint's own Claude Console organization only
    # (commercial terms: no training on inputs/outputs).
    claude_model: str = field(default_factory=lambda: _env("GR_CLAUDE_MODEL", "claude-opus-5-5"))
    claude_effort: str = field(default_factory=lambda: _env("GR_CLAUDE_EFFORT", "low"))
    ai_enabled: bool = field(default_factory=lambda: _env("GR_AI_ENABLED", "1") != "0")

    # Google Drive / Sheets
    images_folder_id: str = field(
        default_factory=lambda: _env("GR_IMAGES_FOLDER_ID", "1JPcfZ8YGP9qNB8yVvB0U_0oGhTU7LZgv")
    )
    sample_lists_folder_id: str = field(
        default_factory=lambda: _env("GR_SAMPLE_LISTS_FOLDER_ID", "17itc0KuyfmCuIUQIPwROPCUthoUq2_io")
    )
    ids_tab: str = field(default_factory=lambda: _env("GR_IDS_TAB", "Glint IDs"))
    grossing_tab: str = field(default_factory=lambda: _env("GR_GROSSING_TAB", "Grossing"))

    # Shared secret the phone app sends in the X-API-Key header.
    service_token: str = field(default_factory=lambda: _env("GR_SERVICE_TOKEN"))

    calibration: TableCalibration = field(default_factory=lambda: _calibration_from_env())


def _calibration_from_env() -> TableCalibration:
    rect = _env("GR_MARKER_RECT_MM")
    if not rect:
        return TableCalibration()
    w, h = (float(x) for x in rect.split(","))
    return TableCalibration(width_mm=w, height_mm=h)


def get_settings() -> Settings:
    return Settings()
