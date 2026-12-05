package com.glintlab.grosscam.core

import nu.pattern.OpenCV
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.Objdetect
import kotlin.math.abs
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic table photos: markers at known mm positions, a tissue ellipse of known size,
 *  grid lines, a blue glove crossing the zone edge, and a mild perspective tilt. */
class MeasureTest {
    private val layout = TableLayout()
    private val ppm = 6.0       // synthetic photo resolution
    private val margin = 60.0

    @BeforeTest fun load() = OpenCV.loadLocally()

    private fun px(mm: Double) = (mm + margin) * ppm

    private fun photo(lenMm: Double, widMm: Double, angle: Double, glove: Boolean = false, grid: Boolean = true): Mat {
        val W = ((layout.markerW + 2 * margin) * ppm).toInt()
        val H = ((layout.markerH + 2 * margin) * ppm).toInt()
        val img = Mat(H, W, CvType.CV_8UC3, Scalar(205.0, 210.0, 200.0))
        if (grid) {  // 1 cm grid of thin dark lines (0.5 mm), like a ruled cutting board
            var x = 0.0
            while (x <= layout.markerW) { Imgproc.line(img, Point(px(x), 0.0), Point(px(x), H.toDouble()), Scalar(120.0, 120.0, 120.0), 3); x += 10 }
            var y = 0.0
            while (y <= layout.markerH) { Imgproc.line(img, Point(0.0, px(y)), Point(W.toDouble(), px(y)), Scalar(120.0, 120.0, 120.0), 3); y += 10 }
        }
        val dict = Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50)
        val mpx = (40 * ppm).toInt()
        listOf(0.0 to 0.0, layout.markerW to 0.0, layout.markerW to layout.markerH, 0.0 to layout.markerH).forEachIndexed { id, (cx, cy) ->
            val m = Mat()
            Objdetect.generateImageMarker(dict, id, mpx, m)
            val x = (px(cx) - mpx / 2).toInt(); val y = (px(cy) - mpx / 2).toInt()
            Imgproc.rectangle(img, Rect(x - 20, y - 20, mpx + 40, mpx + 40), Scalar(255.0, 255.0, 255.0), -1)
            val c = Mat(); Imgproc.cvtColor(m, c, Imgproc.COLOR_GRAY2BGR)
            c.copyTo(img.submat(Rect(x, y, mpx, mpx)))
        }
        val t = layout.tissue
        Imgproc.ellipse(img, Point(px(t.x + t.w / 2), px(t.y + t.h / 2)), Size(lenMm / 2 * ppm, widMm / 2 * ppm), angle, 0.0, 360.0, Scalar(70.0, 60.0, 150.0), -1)
        if (glove) {  // blue glove entering from the zone's left edge
            Imgproc.ellipse(img, Point(px(t.x), px(t.y + 60)), Size(45 * ppm, 25 * ppm), 0.0, 0.0, 360.0, Scalar(200.0, 90.0, 40.0), -1)
        }
        val src = MatOfPoint2f(Point(0.0, 0.0), Point(W.toDouble(), 0.0), Point(W.toDouble(), H.toDouble()), Point(0.0, H.toDouble()))
        val dst = MatOfPoint2f(Point(40.0, 30.0), Point(W - 10.0, 0.0), Point(W - 50.0, H - 20.0), Point(0.0, H - 40.0))
        val out = Mat()
        Imgproc.warpPerspective(img, out, Imgproc.getPerspectiveTransform(src, dst), Size(W.toDouble(), H.toDouble()),
            Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(205.0, 210.0, 200.0))
        return out
    }

    private fun measure(img: Mat): TissueResult {
        val gray = Mat(); Imgproc.cvtColor(img, gray, Imgproc.COLOR_BGR2GRAY)
        val cal = assertNotNull(Measure.findCalibration(gray, layout))
        assertTrue(cal.reprojectionErrorMm < 0.5)
        return Measure.measureTissue(Measure.warpZone(img, cal, layout.tissue, layout.pxPerMm), layout.pxPerMm)
    }

    @Test fun measuresKnownEllipses() {
        for ((l, w, a) in listOf(Triple(30.0, 18.0, 25.0), Triple(12.0, 6.0, 80.0), Triple(55.0, 25.0, 0.0))) {
            val r = measure(photo(l, w, a))
            val p = r.pieces.first()
            assertTrue(abs(p.lengthMm - l) <= 1.0 && abs(p.widthMm - w) <= 1.0, "expected $l x $w, got ${p.lengthMm} x ${p.widthMm} ${r.flags}")
            assertTrue(r.pieces.size == 1, "grid lines must not count as tissue: ${r.pieces.size}")
        }
    }

    @Test fun gloveIsFlaggedNotMeasured() {
        val r = measure(photo(30.0, 18.0, 25.0, glove = true))
        assertTrue(r.pieces.size == 1 && abs(r.pieces[0].lengthMm - 30) <= 1.0)
        assertTrue(r.flags.any { "glove" in it || "edge" in it }, r.flags.toString())
    }

    @Test fun noMarkersNoCalibration() {
        val img = Mat(800, 1000, CvType.CV_8UC3, Scalar(200.0, 200.0, 200.0))
        val gray = Mat(); Imgproc.cvtColor(img, gray, Imgproc.COLOR_BGR2GRAY)
        assertNull(Measure.findCalibration(gray, layout))
    }
}
