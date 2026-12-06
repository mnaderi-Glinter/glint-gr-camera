package com.glintlab.grosscam.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class Kind { TISSUE, CASSETTE, SLIDE, CONTAINER, GLOVE, INSTRUMENT, OTHER }

data class SceneObject(
    val kind: Kind,
    /** Contour and box in work-area top-down pixels. */
    val contour: MatOfPoint,
    val box: Rect,
    val lengthMm: Double,
    val widthMm: Double,
    val areaMm2: Double,
    /** Area / min-area-rectangle area: ~1 for cassettes and slides, lower for tissue. */
    val rectangularity: Double,
    /** Lab chroma (0 = grey/white) and hue sign of the object's mean colour. */
    val chroma: Double,
    val meanA: Double,
    val meanB: Double,
    val touchesEdge: Boolean,
    val reason: String,
) {
    /** Box in work-area mm, for cropping at a higher resolution. */
    fun boxMm(pxPerMm: Double, padMm: Double = 3.0) = RectMm(
        box.x / pxPerMm - padMm, box.y / pxPerMm - padMm, box.width / pxPerMm + 2 * padMm, box.height / pxPerMm + 2 * padMm)
}

data class SceneResult(val objects: List<SceneObject>, val flags: List<String>) {
    fun of(kind: Kind) = objects.filter { it.kind == kind }

    fun tissue(): TissueResult {
        val t = of(Kind.TISSUE).filter { !it.touchesEdge }.sortedByDescending { it.areaMm2 }
        val f = flags.toMutableList()
        if (t.isEmpty()) f += "no tissue found"
        return TissueResult(t.map { TissuePiece(it.lengthMm, it.widthMm, it.areaMm2, it.contour) }, f)
    }
}

/**
 * One work zone, no taped boxes: find every object on the table and sort it by size, shape and
 * colour. Typical sizes: cassette 41 x 28 mm, slide 75 x 25 mm (glass may show only its label end),
 * container > 45 mm. Tissue is what's left: irregular and not grey/white plastic.
 * Text found later by OCR can correct the kind (tissue never carries printed text): see [withText].
 */
object Scene {
    data class Params(
        val measure: MeasureParams = MeasureParams(),
        val cassetteL: ClosedFloatingPointRange<Double> = 34.0..50.0,
        val cassetteW: ClosedFloatingPointRange<Double> = 22.0..34.0,
        val slideL: ClosedFloatingPointRange<Double> = 68.0..80.0,
        val slideW: ClosedFloatingPointRange<Double> = 20.0..30.0,
        /** Frosted / printed label end of a slide when the glass itself doesn't show. */
        val slideLabelL: ClosedFloatingPointRange<Double> = 18.0..32.0,
        val slideLabelW: ClosedFloatingPointRange<Double> = 18.0..28.0,
        val rectMin: Double = 0.82,
        val containerMinMm: Double = 45.0,
        val gloveMinAreaMm2: Double = 1500.0,
        val tissueMaxAreaMm2: Double = 2500.0,
        /** Below this chroma an object is grey/white (plastic, paper, glass), not tissue. */
        val greyChroma: Double = 8.0,
    )

    fun find(workBgr: Mat, layout: TableLayout, p: Params = Params()): SceneResult {
        val ppm = layout.pxPerMm
        val rows = workBgr.rows(); val cols = workBgr.cols()
        val ignore = layout.markerCorners().map {
            Rect((it.x * ppm).roundToInt(), (it.y * ppm).roundToInt(), (it.w * ppm).roundToInt(), (it.h * ppm).roundToInt())
        }
        val (mask, lab) = Measure.foregroundMask(workBgr, ppm, p.measure, ignore)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        val s2 = ppm * ppm
        val edge = (2.0 * ppm).roundToInt()
        val objects = ArrayList<SceneObject>()
        val blob = Mat(rows, cols, CvType.CV_8U)
        for (c in contours) {
            val area = Imgproc.contourArea(c) / s2
            if (area < p.measure.minPieceAreaMm2) continue
            val r = Imgproc.boundingRect(c)
            blob.setTo(Scalar(0.0))
            Imgproc.drawContours(blob, listOf(c), -1, Scalar(255.0), -1)
            val mean = Core.mean(lab, blob)
            val a = mean.`val`[1] - 128.0; val b = mean.`val`[2] - 128.0
            val rr = Imgproc.minAreaRect(MatOfPoint2f(*c.toArray()))
            val l = max(rr.size.width, rr.size.height) / ppm
            val w = min(rr.size.width, rr.size.height) / ppm
            val rect = if (l * w > 0) area / (l * w) else 0.0
            val touches = r.x <= edge || r.y <= edge || r.x + r.width >= cols - edge || r.y + r.height >= rows - edge
            val chroma = sqrt(a * a + b * b)
            val (kind, why) = classify(l, w, area, rect, chroma, b, touches, perimeterMm = Imgproc.arcLength(MatOfPoint2f(*c.toArray()), true) / ppm, p = p)
            objects += SceneObject(kind, c, r, round1(l), round1(w), round1(area), rect, chroma, a, b, touches, why)
        }
        blob.release(); mask.release(); lab.release()
        val flags = LinkedHashSet<String>()
        if (objects.any { it.kind == Kind.GLOVE }) flags += "hand or glove in view"
        if (objects.any { it.kind == Kind.TISSUE && it.touchesEdge }) flags += "possible tissue at the edge of the area (not measured)"
        if (objects.count { it.kind == Kind.TISSUE } > 6) flags += "many tissue-like objects: check the photo"
        return SceneResult(objects.sortedBy { it.kind.ordinal }, flags.toList())
    }

    fun classify(l: Double, w: Double, area: Double, rect: Double, chroma: Double, b: Double,
                 touches: Boolean, perimeterMm: Double, p: Params = Params()): Pair<Kind, String> {
        val circular = 4 * PI * area / (perimeterMm * perimeterMm)
        return when {
            rect >= p.rectMin && l in p.slideL && w in p.slideW -> Kind.SLIDE to "75 x 25 mm rectangle"
            rect >= p.rectMin && l in p.cassetteL && w in p.cassetteW -> Kind.CASSETTE to "41 x 28 mm rectangle"
            rect >= p.rectMin + 0.05 && l in p.slideLabelL && w in p.slideLabelW && chroma < p.greyChroma ->
                Kind.SLIDE to "white label-sized rectangle"
            b < p.measure.gloveBlueMax && (area >= p.gloveMinAreaMm2 || touches) -> Kind.GLOVE to "large blue"
            l >= 60 && l / max(w, 0.1) >= 6 -> Kind.INSTRUMENT to "long and thin"
            w >= p.containerMinMm || (circular > 0.8 && l >= p.containerMinMm * 0.8) -> Kind.CONTAINER to "large or round"
            area > p.tissueMaxAreaMm2 -> Kind.OTHER to "large, irregular"
            chroma < p.greyChroma && rect >= p.rectMin -> Kind.OTHER to "grey/white rectangle"
            else -> Kind.TISSUE to "small, irregular or tissue-coloured"
        }
    }

    /** OCR found printed text on this object: it can't be tissue. */
    fun withText(o: SceneObject, p: Params = Params()): SceneObject {
        if (o.kind !in setOf(Kind.TISSUE, Kind.OTHER)) return o
        val k = when {
            o.lengthMm >= 60 && o.widthMm <= p.slideW.endInclusive + 4 -> Kind.SLIDE
            o.widthMm >= p.containerMinMm * 0.8 || o.areaMm2 > 2500 -> Kind.CONTAINER
            o.lengthMm <= p.slideLabelL.endInclusive && o.widthMm <= p.slideLabelW.endInclusive -> Kind.SLIDE
            else -> Kind.CASSETTE
        }
        return o.copy(kind = k, reason = o.reason + "; has printed text")
    }

    private val colours = mapOf(
        Kind.TISSUE to Scalar(60.0, 60.0, 230.0), Kind.CASSETTE to Scalar(0.0, 170.0, 255.0),
        Kind.SLIDE to Scalar(230.0, 160.0, 0.0), Kind.CONTAINER to Scalar(40.0, 180.0, 40.0),
        Kind.GLOVE to Scalar(200.0, 0.0, 200.0), Kind.INSTRUMENT to Scalar(90.0, 90.0, 90.0),
        Kind.OTHER to Scalar(150.0, 150.0, 150.0),
    )

    fun annotate(workBgr: Mat, scene: SceneResult): Mat {
        val out = workBgr.clone()
        var t = 0
        for (o in scene.objects) {
            val c = colours.getValue(o.kind)
            Imgproc.drawContours(out, listOf(o.contour), -1, c, 3)
            val label = if (o.kind == Kind.TISSUE) "T${++t}: ${fmt(o.lengthMm)} x ${fmt(o.widthMm)} mm" else o.kind.name.lowercase()
            Imgproc.putText(out, label, Point(o.box.x.toDouble(), max(30, o.box.y - 10).toDouble()),
                Imgproc.FONT_HERSHEY_SIMPLEX, 1.0, c, 2)
        }
        return out
    }

    private fun round1(d: Double) = (d * 10).roundToInt() / 10.0
    private fun fmt(d: Double) = if (d >= 10) d.roundToInt().toString() else "%.1f".format(d)
}
