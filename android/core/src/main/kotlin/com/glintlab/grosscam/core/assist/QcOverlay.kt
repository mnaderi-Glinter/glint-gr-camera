package com.glintlab.grosscam.core.assist

import com.glintlab.grosscam.core.TissuePiece
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Measurement QC overlay on a copy of the gross photo (the original stays untouched):
 * camera-measured values in cyan ("AI", not for reporting), operator-dictated values in orange ("User").
 * Both are shown when both exist; no difference is shown. Thickness and the full list go in a corner box.
 */
object QcOverlay {
    /** BGR */
    val CYAN = Scalar(255.0, 255.0, 0.0)
    val ORANGE = Scalar(0.0, 140.0, 255.0)
    private val WHITE = Scalar(255.0, 255.0, 255.0)
    private val FONT = Imgproc.FONT_HERSHEY_SIMPLEX

    data class Info(val project: String, val sampleId: String, val time: String, val operator: String = "")

    /** [work] is the flattened top-down work area at [pxPerMm]; [pieces] were measured on it. */
    fun draw(work: Mat, pxPerMm: Double, pieces: List<TissuePiece>, userDims: List<Double>, info: Info): Mat {
        val out = work.clone()
        val scale = max(0.6, out.cols() / 2000.0)
        val thick = max(2, (2 * scale).toInt())

        pieces.forEachIndexed { i, p ->
            Imgproc.drawContours(out, listOf(p.contour), -1, CYAN, max(1, thick / 2))
            val rr = Imgproc.minAreaRect(MatOfPoint2f(*p.contour.toArray()))
            // Long axis and short axis through the centre.
            val wLong = rr.size.width >= rr.size.height
            val a = Math.toRadians(rr.angle + if (wLong) 0.0 else 90.0)
            val half = max(rr.size.width, rr.size.height) / 2; val halfS = min(rr.size.width, rr.size.height) / 2
            val c = rr.center
            val ax = Point(cos(a), sin(a)); val bx = Point(-sin(a), cos(a))
            arrow(out, Point(c.x - ax.x * half, c.y - ax.y * half), Point(c.x + ax.x * half, c.y + ax.y * half), CYAN, thick)
            arrow(out, Point(c.x - bx.x * halfS, c.y - bx.y * halfS), Point(c.x + bx.x * halfS, c.y + bx.y * halfS), CYAN, thick)
            val box = Imgproc.boundingRect(p.contour)
            val y0 = max(30.0 * scale, box.y - 12.0 * scale)
            val tag = if (pieces.size > 1) "T${i + 1} " else ""
            text(out, "${tag}AI ${ReadBack.mm(p.lengthMm)} x ${ReadBack.mm(p.widthMm)} mm", Point(box.x.toDouble(), y0), CYAN, scale)
            if (i == 0 && userDims.isNotEmpty()) {
                text(out, "User ${userDims.joinToString(" x ") { ReadBack.mm(it) }} mm",
                    Point(box.x.toDouble(), min(out.rows() - 10.0, box.y + box.height + 34.0 * scale)), ORANGE, scale)
            }
        }

        // Corner box: who/what/when, every value, legend.
        val lines = mutableListOf<Pair<String, Scalar>>()
        lines += "${info.project}  ${info.sampleId.ifEmpty { "(no sample ID)" }}" to WHITE
        lines += (info.time + if (info.operator.isNotEmpty()) "  ${info.operator}" else "") to WHITE
        if (pieces.isEmpty()) lines += "AI: not measured" to CYAN
        pieces.forEachIndexed { i, p ->
            lines += "AI${if (pieces.size > 1) " T${i + 1}" else ""}: ${ReadBack.mm(p.lengthMm)} x ${ReadBack.mm(p.widthMm)} mm" to CYAN
        }
        if (userDims.isNotEmpty()) {
            val names = listOf("L", "W", "T")
            lines += "User: " + userDims.mapIndexed { i, v -> "${names.getOrElse(i) { "" }} ${ReadBack.mm(v)}" }.joinToString("  ") + " mm" to ORANGE
        }
        lines += "Cyan = AI (not for reporting)" to CYAN
        lines += "Orange = User (dictated)" to ORANGE
        val lh = (34 * scale).toInt()
        val w = (lines.maxOf { it.first.length } * 17 * scale).toInt() + 20
        val h = lines.size * lh + 16
        val roi = out.submat(Rect(0, 0, min(w, out.cols()), min(h, out.rows())))
        Core.multiply(roi, Scalar(0.35, 0.35, 0.35), roi)   // darken behind the text
        lines.forEachIndexed { i, (s, col) -> text(out, s, Point(10.0, (i + 1) * lh.toDouble()), col, scale) }
        return out
    }

    /** Machine-readable copy of the same values, saved next to the photo. */
    fun json(pieces: List<TissuePiece>, userDims: List<Double>, info: Info, pxPerMm: Double): String = JSONObject()
        .put("project", info.project).put("sampleId", info.sampleId).put("time", info.time).put("operator", info.operator)
        .put("pxPerMm", pxPerMm)
        .put("ai", JSONArray(pieces.map { JSONObject().put("lengthMm", it.lengthMm).put("widthMm", it.widthMm).put("areaMm2", it.areaMm2) }))
        .put("aiNote", "camera-measured, not for reporting until validated")
        .put("user", JSONObject().apply {
            userDims.getOrNull(0)?.let { put("lengthMm", it) }
            userDims.getOrNull(1)?.let { put("widthMm", it) }
            userDims.getOrNull(2)?.let { put("thicknessMm", it) }
        })
        .toString(2)

    private fun arrow(m: Mat, a: Point, b: Point, c: Scalar, t: Int) {
        Imgproc.arrowedLine(m, a, b, c, t, Imgproc.LINE_AA, 0, 0.06)
        Imgproc.arrowedLine(m, b, a, c, t, Imgproc.LINE_AA, 0, 0.06)
    }

    private fun text(m: Mat, s: String, at: Point, c: Scalar, scale: Double) {
        Imgproc.putText(m, s, at, FONT, 0.9 * scale, Scalar(0.0, 0.0, 0.0), (5 * scale).toInt().coerceAtLeast(3), Imgproc.LINE_AA)
        Imgproc.putText(m, s, at, FONT, 0.9 * scale, c, (2 * scale).toInt().coerceAtLeast(1), Imgproc.LINE_AA)
    }
}
