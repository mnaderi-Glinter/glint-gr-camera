package com.glintlab.grosscam.core

import org.json.JSONObject

/** Rectangle on the table in millimetres, relative to marker 0's centre (x right, y down). */
data class RectMm(val x: Double, val y: Double, val w: Double, val h: Double) {
    fun toJson() = JSONObject().put("x", x).put("y", y).put("w", w).put("h", h)

    companion object {
        fun fromJson(j: JSONObject) = RectMm(j.getDouble("x"), j.getDouble("y"), j.getDouble("w"), j.getDouble("h"))
    }
}

/**
 * The grossing area: four printed ArUco markers (ids 0-3: top-left, top-right, bottom-right,
 * bottom-left as the camera sees them) whose centres form a `markerW` x `markerH` mm rectangle.
 * Everything inside it is one work zone; objects are told apart by shape, size, colour and text.
 */
data class TableLayout(
    val markerW: Double = 400.0,
    val markerH: Double = 300.0,
    /** Printed marker size (black square), mm. */
    val markerMm: Double = 40.0,
    /** Resolution of the flattened top-down image used for finding and measuring objects. */
    val pxPerMm: Double = 5.0,
) {
    fun workArea() = RectMm(0.0, 0.0, markerW, markerH)

    /** Corner squares (in work-area mm) covered by the markers and their white margin. */
    fun markerCorners(): List<RectMm> {
        val r = markerMm / 2 + 8.0
        return listOf(RectMm(0.0, 0.0, r, r), RectMm(markerW - r, 0.0, r, r),
            RectMm(markerW - r, markerH - r, r, r), RectMm(0.0, markerH - r, r, r))
    }

    fun toJson(): String = JSONObject()
        .put("markerW", markerW).put("markerH", markerH).put("markerMm", markerMm)
        .put("pxPerMm", pxPerMm).toString(2)

    companion object {
        fun fromJson(s: String): TableLayout {
            val j = JSONObject(s)
            val d = TableLayout()
            return TableLayout(
                j.optDouble("markerW", d.markerW), j.optDouble("markerH", d.markerH),
                j.optDouble("markerMm", d.markerMm), j.optDouble("pxPerMm", d.pxPerMm),
            )
        }
    }
}
