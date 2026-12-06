package com.glintlab.grosscam.core

import nu.pattern.OpenCV
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.RotatedRect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.Objdetect
import kotlin.math.abs
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic overhead photos: one work zone framed by 4 markers, a 1 cm grid on a dark mat,
 *  tissue, a cassette, a slide, a container, a scalpel and a glove, with a perspective tilt. */
class SceneTest {
    private val layout = TableLayout()
    private val ppm = 6.0
    private val margin = 60.0
    private val table = Scalar(80.0, 85.0, 80.0)   // dark grey cutting mat

    @BeforeTest fun load() = OpenCV.loadLocally()

    private fun px(mm: Double) = (mm + margin) * ppm
    private fun rot(img: Mat, cx: Double, cy: Double, l: Double, w: Double, angle: Double, colour: Scalar) {
        val pts = arrayOfNulls<Point>(4)
        RotatedRect(Point(px(cx), px(cy)), Size(l * ppm, w * ppm), angle).points(pts)
        Imgproc.fillConvexPoly(img, org.opencv.core.MatOfPoint(*pts), colour)
    }

    private fun photo(draw: (Mat) -> Unit): Mat {
        val W = ((layout.markerW + 2 * margin) * ppm).toInt()
        val H = ((layout.markerH + 2 * margin) * ppm).toInt()
        val img = Mat(H, W, CvType.CV_8UC3, table)
        var x = 0.0
        while (x <= layout.markerW) { Imgproc.line(img, Point(px(x), 0.0), Point(px(x), H.toDouble()), Scalar(130.0, 130.0, 130.0), 3); x += 10 }
        var y = 0.0
        while (y <= layout.markerH) { Imgproc.line(img, Point(0.0, px(y)), Point(W.toDouble(), px(y)), Scalar(130.0, 130.0, 130.0), 3); y += 10 }
        val dict = Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50)
        val mpx = (layout.markerMm * ppm).toInt()
        listOf(0.0 to 0.0, layout.markerW to 0.0, layout.markerW to layout.markerH, 0.0 to layout.markerH).forEachIndexed { id, (cx, cy) ->
            val m = Mat(); Objdetect.generateImageMarker(dict, id, mpx, m)
            val mx = (px(cx) - mpx / 2).toInt(); val my = (px(cy) - mpx / 2).toInt()
            Imgproc.rectangle(img, Rect(mx - 24, my - 24, mpx + 48, mpx + 48), Scalar(255.0, 255.0, 255.0), -1)
            val c = Mat(); Imgproc.cvtColor(m, c, Imgproc.COLOR_GRAY2BGR); c.copyTo(img.submat(Rect(mx, my, mpx, mpx)))
        }
        draw(img)
        val src = MatOfPoint2f(Point(0.0, 0.0), Point(W.toDouble(), 0.0), Point(W.toDouble(), H.toDouble()), Point(0.0, H.toDouble()))
        val dst = MatOfPoint2f(Point(40.0, 30.0), Point(W - 10.0, 0.0), Point(W - 50.0, H - 20.0), Point(0.0, H - 40.0))
        val out = Mat()
        Imgproc.warpPerspective(img, out, Imgproc.getPerspectiveTransform(src, dst), Size(W.toDouble(), H.toDouble()),
            Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, table)
        return out
    }

    private fun scene(img: Mat): SceneResult {
        val gray = Mat(); Imgproc.cvtColor(img, gray, Imgproc.COLOR_BGR2GRAY)
        val cal = assertNotNull(Measure.findCalibration(gray, layout))
        assertTrue(cal.reprojectionErrorMm < 0.5)
        return Scene.find(Measure.warpZone(img, cal, layout.workArea(), layout.pxPerMm), layout)
    }

    private val pink = Scalar(150.0, 140.0, 215.0)

    @Test fun measuresTissueAlone() {
        for ((l, w, a) in listOf(Triple(30.0, 18.0, 25.0), Triple(12.0, 6.0, 80.0), Triple(55.0, 25.0, 0.0))) {
            val s = scene(photo { Imgproc.ellipse(it, Point(px(150.0), px(150.0)), Size(l / 2 * ppm, w / 2 * ppm), a, 0.0, 360.0, pink, -1) })
            val t = s.tissue().pieces
            assertEquals(1, t.size, "grid lines must not count: ${s.objects.map { it.kind to it.reason }}")
            assertTrue(abs(t[0].lengthMm - l) <= 1.0 && abs(t[0].widthMm - w) <= 1.0, "expected $l x $w, got ${t[0].lengthMm} x ${t[0].widthMm}")
        }
    }

    @Test fun sortsEverythingInOneZone() {
        val s = scene(photo {
            Imgproc.ellipse(it, Point(px(120.0), px(150.0)), Size(15 * ppm, 9 * ppm), 30.0, 0.0, 360.0, pink, -1)  // tissue 30 x 18
            Imgproc.ellipse(it, Point(px(160.0), px(220.0)), Size(4 * ppm, 3 * ppm), 0.0, 0.0, 360.0, pink, -1)    // small piece 8 x 6
            rot(it, 300.0, 80.0, 41.0, 28.0, 15.0, Scalar(40.0, 140.0, 240.0))      // orange cassette
            rot(it, 310.0, 200.0, 75.0, 25.0, 80.0, Scalar(235.0, 235.0, 230.0))    // white slide
            Imgproc.circle(it, Point(px(80.0), px(80.0)), (35 * ppm).toInt(), Scalar(200.0, 200.0, 190.0), -1) // container lid, 70 mm
            rot(it, 200.0, 270.0, 140.0, 8.0, 5.0, Scalar(170.0, 170.0, 175.0))     // scalpel
        })
        val kinds = s.objects.groupingBy { it.kind }.eachCount()
        assertEquals(2, kinds[Kind.TISSUE], s.objects.map { "${it.kind} ${it.lengthMm}x${it.widthMm} ${it.reason}" }.toString())
        assertEquals(1, kinds[Kind.CASSETTE]); assertEquals(1, kinds[Kind.SLIDE])
        assertEquals(1, kinds[Kind.CONTAINER]); assertEquals(1, kinds[Kind.INSTRUMENT])
        val big = s.tissue().pieces.first()
        assertTrue(abs(big.lengthMm - 30) <= 1.0 && abs(big.widthMm - 18) <= 1.0, "${big.lengthMm} x ${big.widthMm}")
    }

    @Test fun gloveIsNotTissue() {
        val s = scene(photo {
            Imgproc.ellipse(it, Point(px(150.0), px(150.0)), Size(15 * ppm, 9 * ppm), 25.0, 0.0, 360.0, pink, -1)
            Imgproc.ellipse(it, Point(px(-10.0), px(200.0)), Size(60 * ppm, 30 * ppm), 0.0, 0.0, 360.0, Scalar(200.0, 90.0, 40.0), -1)
        })
        assertEquals(1, s.tissue().pieces.size)
        assertTrue(s.objects.any { it.kind == Kind.GLOVE } && s.flags.any { "glove" in it })
    }

    @Test fun textTurnsBlobIntoLabel() {
        val s = scene(photo { rot(it, 200.0, 150.0, 30.0, 20.0, 0.0, Scalar(150.0, 150.0, 215.0)) })  // pink-ish, label-sized
        val o = s.objects.single()
        assertEquals(Kind.SLIDE, Scene.withText(o).kind)
    }

    @Test fun noMarkersNoCalibration() {
        val img = Mat(800, 1000, CvType.CV_8UC3, Scalar(200.0, 200.0, 200.0))
        val gray = Mat(); Imgproc.cvtColor(img, gray, Imgproc.COLOR_BGR2GRAY)
        assertNull(Measure.findCalibration(gray, layout))
    }
}
