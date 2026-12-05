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
 * The taped layout of the grossing area. Four printed ArUco markers (ids 0-3: top-left,
 * top-right, bottom-right, bottom-left as the camera sees them) frame the area; their
 * centres form a `markerW` x `markerH` mm rectangle. Inside it, taped zones:
 *  - tissue: anything here that isn't table is measured as tissue
 *  - cassette / slide / container: text read here goes to sheet columns B / C / D
 */
data class TableLayout(
    val markerW: Double = 400.0,
    val markerH: Double = 300.0,
    val tissue: RectMm = RectMm(15.0, 15.0, 230.0, 270.0),
    val container: RectMm = RectMm(260.0, 15.0, 125.0, 125.0),
    val cassette: RectMm = RectMm(260.0, 155.0, 60.0, 130.0),
    val slide: RectMm = RectMm(330.0, 155.0, 55.0, 130.0),
    /** Resolution of the flattened top-down image used for measuring. */
    val pxPerMm: Double = 5.0,
) {
    fun labelZones(): Map<String, RectMm> = linkedMapOf("cassette" to cassette, "slide" to slide, "container" to container)

    fun toJson(): String = JSONObject()
        .put("markerW", markerW).put("markerH", markerH)
        .put("tissue", tissue.toJson()).put("container", container.toJson())
        .put("cassette", cassette.toJson()).put("slide", slide.toJson())
        .put("pxPerMm", pxPerMm).toString(2)

    companion object {
        fun fromJson(s: String): TableLayout {
            val j = JSONObject(s)
            val d = TableLayout()
            return TableLayout(
                j.optDouble("markerW", d.markerW), j.optDouble("markerH", d.markerH),
                j.optJSONObject("tissue")?.let(RectMm::fromJson) ?: d.tissue,
                j.optJSONObject("container")?.let(RectMm::fromJson) ?: d.container,
                j.optJSONObject("cassette")?.let(RectMm::fromJson) ?: d.cassette,
                j.optJSONObject("slide")?.let(RectMm::fromJson) ?: d.slide,
                j.optDouble("pxPerMm", d.pxPerMm),
            )
        }
    }
}
