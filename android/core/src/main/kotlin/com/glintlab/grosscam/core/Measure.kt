package com.glintlab.grosscam.core

import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.ArucoDetector
import org.opencv.objdetect.DetectorParameters
import org.opencv.objdetect.Objdetect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Image pixels -> table millimetres (origin at marker 0's centre). */
class Calibration(val imageToMm: Mat, val reprojectionErrorMm: Double)

data class TissuePiece(
    val lengthMm: Double,
    val widthMm: Double,
    val areaMm2: Double,
    /** Contour in tissue-zone top-down pixels (for drawing). */
    val contour: MatOfPoint,
)

data class TissueResult(val pieces: List<TissuePiece>, val flags: List<String>)

data class MeasureParams(
    /** Colour difference from the table (Lab units) that counts as "not table". */
    val colourThreshold: Double = 16.0,
    /** Features thinner than this (grid lines, pen marks) are ignored. */
    val minFeatureMm: Double = 1.5,
    val minPieceAreaMm2: Double = 6.0,
    /** b* below this (Lab, 0-centred) = blue/purple nitrile glove. */
    val gloveBlueMax: Double = -22.0,
)

object Measure {
    private val markerIds = intArrayOf(0, 1, 2, 3)

    /** Centres of the table markers found in the photo, by marker id. */
    fun detectMarkers(gray: Mat): Map<Int, Point> {
        val detector = ArucoDetector(
            Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50),
            DetectorParameters().apply { set_cornerRefinementMethod(Objdetect.CORNER_REFINE_SUBPIX) },
        )
        val corners = ArrayList<Mat>()
        val ids = Mat()
        detector.detectMarkers(gray, corners, ids)
        val centres = HashMap<Int, Point>()
        for (i in 0 until ids.rows()) {
            val c = corners[i]
            var sx = 0.0; var sy = 0.0
            for (k in 0 until 4) { val p = c.get(0, k); sx += p[0]; sy += p[1] }
            centres[ids.get(i, 0)[0].toInt()] = Point(sx / 4, sy / 4)
        }
        return centres
    }

    fun findCalibration(gray: Mat, layout: TableLayout): Calibration? = calibrate(detectMarkers(gray), layout)

    fun calibrate(centres: Map<Int, Point>, layout: TableLayout): Calibration? {
        if (markerIds.any { it !in centres }) return null

        val w = layout.markerW; val h = layout.markerH
        val src = MatOfPoint2f(*markerIds.map { centres[it]!! }.toTypedArray())
        val dst = MatOfPoint2f(Point(0.0, 0.0), Point(w, 0.0), Point(w, h), Point(0.0, h))
        val hm = Calib3d.findHomography(src, dst)
        if (hm.empty()) return null
        val proj = MatOfPoint2f()
        Core.perspectiveTransform(src, proj, hm)
        val err = proj.toArray().zip(dst.toArray()).maxOf { (a, b) -> max(kotlin.math.abs(a.x - b.x), kotlin.math.abs(a.y - b.y)) }
        return Calibration(hm, err)
    }

    /** Flattened, top-down image of one table rectangle at `pxPerMm`. */
    fun warpZone(bgr: Mat, cal: Calibration, zone: RectMm, pxPerMm: Double): Mat {
        val t = Mat(3, 3, CvType.CV_64F)
        t.put(0, 0, pxPerMm, 0.0, -pxPerMm * zone.x, 0.0, pxPerMm, -pxPerMm * zone.y, 0.0, 0.0, 1.0)
        val m = Mat()
        Core.gemm(t, cal.imageToMm, 1.0, Mat(), 0.0, m)
        val out = Mat()
        Imgproc.warpPerspective(bgr, out, m, Size(zone.w * pxPerMm, zone.h * pxPerMm), Imgproc.INTER_LINEAR)
        return out
    }

    /**
     * Find and measure tissue in a flattened tissue-zone image (`pxPerMm` resolution).
     * Pieces touching the zone edge, and blue glove-coloured blobs, are skipped and flagged.
     */
    /** Mask of everything that isn't table (thin lines removed) plus the Lab image. `ignore` areas are blanked. */
    fun foregroundMask(zoneBgr: Mat, pxPerMm: Double, p: MeasureParams = MeasureParams(), ignore: List<Rect> = emptyList()): Pair<Mat, Mat> {
        val rows = zoneBgr.rows(); val cols = zoneBgr.cols()
        val lab = Mat()
        Imgproc.cvtColor(zoneBgr, lab, Imgproc.COLOR_BGR2Lab)
        val buf = ByteArray(rows * cols * 3)
        lab.get(0, 0, buf)

        // Table colour = median of a ring along the zone's border.
        val ring = (3 * pxPerMm).roundToInt().coerceAtLeast(2)
        val ls = ArrayList<Int>(); val `as` = ArrayList<Int>(); val bs = ArrayList<Int>()
        for (y in 0 until rows) for (x in 0 until cols) {
            if (y < ring || y >= rows - ring || x < ring || x >= cols - ring) {
                val i = (y * cols + x) * 3
                ls += buf[i].toInt() and 0xff; `as` += buf[i + 1].toInt() and 0xff; bs += buf[i + 2].toInt() and 0xff
            }
        }
        val bgL = median(ls); val bgA = median(`as`); val bgB = median(bs)

        // Pixels whose colour differs from the table. L (brightness) counts half, to tolerate shadows.
        val mask = Mat(rows, cols, CvType.CV_8U)
        val m = ByteArray(rows * cols)
        for (k in 0 until rows * cols) {
            val i = k * 3
            val dl = ((buf[i].toInt() and 0xff) - bgL) * (100.0 / 255.0) * 0.5
            val da = ((buf[i + 1].toInt() and 0xff) - bgA).toDouble()
            val db = ((buf[i + 2].toInt() and 0xff) - bgB).toDouble()
            m[k] = if (sqrt(dl * dl + da * da + db * db) > p.colourThreshold) 255.toByte() else 0
        }
        mask.put(0, 0, m)
        for (r in ignore) Imgproc.rectangle(mask, r, Scalar(0.0), -1)

        val open = odd((p.minFeatureMm * pxPerMm).roundToInt())
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(open.toDouble(), open.toDouble())))
        val close = odd((1.0 * pxPerMm).roundToInt())
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(close.toDouble(), close.toDouble())), Point(-1.0, -1.0), 2)

        return mask to lab
    }

    fun measureTissue(zoneBgr: Mat, pxPerMm: Double, p: MeasureParams = MeasureParams()): TissueResult {
        val rows = zoneBgr.rows(); val cols = zoneBgr.cols()
        val (mask, lab) = foregroundMask(zoneBgr, pxPerMm, p)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

        val pieces = ArrayList<TissuePiece>()
        val flags = LinkedHashSet<String>()
        val edge = (1.0 * pxPerMm).roundToInt()
        val s2 = pxPerMm * pxPerMm
        for (c in contours) {
            val area = Imgproc.contourArea(c) / s2
            if (area < p.minPieceAreaMm2) continue
            val r: Rect = Imgproc.boundingRect(c)
            val blobMask = Mat.zeros(rows, cols, CvType.CV_8U)
            Imgproc.drawContours(blobMask, listOf(c), -1, Scalar(255.0), -1)
            val mean = Core.mean(lab, blobMask)
            if (mean.`val`[2] - 128.0 < p.gloveBlueMax) { flags += "glove or hand in tissue zone"; continue }
            if (r.x <= edge || r.y <= edge || r.x + r.width >= cols - edge || r.y + r.height >= rows - edge) {
                flags += "something crosses the tissue zone edge (not measured)"; continue
            }
            val rr = Imgproc.minAreaRect(MatOfPoint2f(*c.toArray()))
            val l = max(rr.size.width, rr.size.height) / pxPerMm
            val w = min(rr.size.width, rr.size.height) / pxPerMm
            pieces += TissuePiece(round1(l), round1(w), round1(area), c)
        }
        if (pieces.isEmpty() && flags.isEmpty()) flags += "no tissue found in tissue zone"
        pieces.sortByDescending { it.areaMm2 }
        return TissueResult(pieces, flags.toList())
    }

    /** Draw outlines and sizes onto a copy of the tissue-zone image. */
    fun annotate(zoneBgr: Mat, result: TissueResult): Mat {
        val out = zoneBgr.clone()
        result.pieces.forEachIndexed { i, p ->
            Imgproc.drawContours(out, listOf(p.contour), -1, Scalar(60.0, 60.0, 230.0), 3)
            val r = Imgproc.boundingRect(p.contour)
            Imgproc.putText(out, "T${i + 1}: ${fmt(p.lengthMm)} x ${fmt(p.widthMm)} mm",
                Point(r.x.toDouble(), max(30, r.y - 10).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX, 1.0, Scalar(60.0, 60.0, 230.0), 2)
        }
        return out
    }

    private fun median(v: ArrayList<Int>): Double { v.sort(); return v[v.size / 2].toDouble() }
    private fun odd(n: Int) = if (n % 2 == 0) n + 1 else max(n, 1)
    private fun round1(d: Double) = (d * 10).roundToInt() / 10.0
    private fun fmt(d: Double) = if (d >= 10) d.roundToInt().toString() else "%.1f".format(d)
}
