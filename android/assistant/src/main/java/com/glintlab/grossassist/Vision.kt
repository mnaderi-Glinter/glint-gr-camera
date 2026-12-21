package com.glintlab.grossassist

import android.graphics.Bitmap
import com.glintlab.grosscam.core.Kind
import com.glintlab.grosscam.core.MatchResult
import com.glintlab.grosscam.core.Measure
import com.glintlab.grosscam.core.SampleEntry
import com.glintlab.grosscam.core.Scene
import com.glintlab.grosscam.core.SceneResult
import com.glintlab.grosscam.core.TableLayout
import com.glintlab.grosscam.core.TissuePiece
import com.glintlab.grosscam.core.assist.CardMarkers
import com.glintlab.grosscam.core.assist.Card
import com.glintlab.grosscam.core.matchSample
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.ArucoDetector
import org.opencv.objdetect.DetectorParameters
import org.opencv.objdetect.Objdetect
import kotlin.math.max

/** On-phone vision: flip card, table markers, objects, tissue size, label text. Blocking: background threads. */
class Vision {
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val barcode = BarcodeScanning.getClient()

    /** What the camera saw of the flip card in one live frame. */
    data class CardReading(val card: Card, val ids: List<Int>, val cardSidePx: Double, val frameW: Int, val ms: Long)

    private val cardDetector by lazy {
        ArucoDetector(Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50), DetectorParameters().apply {
            // Tolerate screens and glossy laminate: wider threshold windows, smaller markers, some perspective.
            set_adaptiveThreshWinSizeMin(5); set_adaptiveThreshWinSizeMax(45); set_adaptiveThreshWinSizeStep(8)
            set_minMarkerPerimeterRate(0.015)
            set_polygonalApproxAccuracyRate(0.05)
            set_errorCorrectionRate(0.8)
        })
    }

    /** Which card side is in a live frame (grayscale Y plane, full analysis resolution). */
    fun card(y: ByteArray, width: Int, height: Int, rowStride: Int): CardReading {
        val t0 = System.currentTimeMillis()
        val m = Mat(height, rowStride, CvType.CV_8U)
        m.put(0, 0, y)
        val gray = m.submat(0, height, 0, width)
        val corners = ArrayList<Mat>(); val ids = Mat()
        cardDetector.detectMarkers(gray, corners, ids)
        val found = (0 until ids.rows()).map { ids.get(it, 0)[0].toInt() }
        var side = 0.0
        found.forEachIndexed { i, id ->
            if (id == CardMarkers.ASSIST_ID || id == CardMarkers.OFF_ID) {
                val c = corners[i]
                val p0 = c.get(0, 0); val p1 = c.get(0, 1)
                side = max(side, Math.hypot(p1[0] - p0[0], p1[1] - p0[1]))
            }
        }
        m.release(); ids.release(); corners.forEach { it.release() }
        return CardReading(CardMarkers.fromIds(found), found, side, width, System.currentTimeMillis() - t0)
    }

    data class Label(val text: String, val source: String, val match: MatchResult?, val cropJpeg: ByteArray)

    /** One analysed still. Keeps the flattened work area so the QC overlay can be drawn at save time. */
    class Shot(
        val photoJpeg: ByteArray,
        val work: Mat?,
        val pxPerMm: Double,
        val pieces: List<TissuePiece>,
        val labels: List<Label>,
        /** Label-shaped objects that OCR couldn't read (candidates for the cloud model). */
        val unreadCrops: List<Pair<String, ByteArray>>,
        val seen: String,
        val failure: String?,
        /** For the self-test: table markers found (0-3) and fit error, and every object with its size. */
        val markers: List<Int> = emptyList(),
        val fitMm: Double = -1.0,
        val objects: List<String> = emptyList(),
    ) {
        fun release() = work?.release()
    }

    fun analyse(file: java.io.File, layout: TableLayout, entries: List<SampleEntry>, readLabels: Boolean, measure: Boolean): Shot {
        val jpeg = file.readBytes()
        val bgr = Imgcodecs.imread(file.absolutePath)   // applies EXIF rotation
        try {
            if (bgr.empty()) return Shot(jpeg, null, layout.pxPerMm, emptyList(), emptyList(), emptyList(), "", "the camera gave an empty picture")
            val gray = Mat().also { Imgproc.cvtColor(bgr, it, Imgproc.COLOR_BGR2GRAY) }
            val markers = Measure.detectMarkers(gray); gray.release()
            val cal = Measure.calibrate(markers, layout)
            val labels = ArrayList<Label>()
            val unread = ArrayList<Pair<String, ByteArray>>()
            if (cal == null) {
                // No markers: no measuring, but a label held up to the camera can still be read.
                if (readLabels) {
                    val small = downscale(bgr, 3000.0)
                    readText(small, entries, "container")?.let { labels += it }
                    if (small !== bgr) small.release()
                }
                val missing = (0..3).filter { it !in markers }
                return Shot(jpeg, null, layout.pxPerMm, emptyList(), labels, unread, "",
                    "I can't see all four table markers (missing ${missing.joinToString()}).", markers.keys.filter { it in 0..3 }.sorted())
            }
            val work = Measure.warpZone(bgr, cal, layout.workArea(), layout.pxPerMm)
            val scene = Scene.find(work, layout)
            if (readLabels) {
                for (o in scene.objects.filter { it.kind in setOf(Kind.CASSETTE, Kind.SLIDE, Kind.CONTAINER, Kind.OTHER) }.take(8)) {
                    val crop = Measure.warpZone(bgr, cal, o.boxMm(layout.pxPerMm), 10.0)
                    val source = when (o.kind) { Kind.CASSETTE -> "cassette"; Kind.SLIDE -> "slide"; else -> "container" }
                    val l = readText(crop, entries, source)
                    if (l != null) labels += l
                    else if (o.kind == Kind.CASSETTE || o.kind == Kind.SLIDE) unread += source to jpegBytes(downscale(crop, 640.0), 80)
                    crop.release()
                }
            }
            val tissue = SceneResult(scene.objects, scene.flags).tissue()
            val counts = scene.objects.groupingBy { it.kind }.eachCount().entries.joinToString { "${it.value} ${it.key.name.lowercase()}" }
            val failure = when {
                !measure -> null
                tissue.pieces.isNotEmpty() -> null
                scene.objects.any { it.kind == Kind.GLOVE } -> "a hand or glove is in the way"
                scene.objects.isEmpty() -> "I don't see anything between the markers"
                else -> "I see $counts, but no tissue"
            }
            return Shot(jpeg, work, layout.pxPerMm, tissue.pieces, labels, unread, counts, failure,
                markers.keys.filter { it in 0..3 }.sorted(), cal.reprojectionErrorMm,
                scene.objects.map { "${it.kind.name.lowercase()} ${it.lengthMm} x ${it.widthMm} mm" })
        } finally {
            bgr.release()
        }
    }

    /** OCR any way round; keep the reading that best fits the sample list. */
    private fun readText(m: Mat, entries: List<SampleEntry>, source: String): Label? {
        val bmp = toBitmap(m)
        var best: Label? = null; var bestScore = -1.0
        runCatching {
            Tasks.await(barcode.process(InputImage.fromBitmap(bmp, 0))).mapNotNull { it.rawValue?.trim() }.firstOrNull { it.isNotEmpty() }
        }.getOrNull()?.let { code ->
            val match = if (entries.isEmpty()) null else matchSample(mapOf("barcode" to listOf(code)), entries)
            return Label(code, "barcode", match, jpegBytes(downscale(m, 640.0), 80))
        }
        for (rot in intArrayOf(0, 90, 180, 270)) {
            val text = runCatching { Tasks.await(ocr.process(InputImage.fromBitmap(bmp, rot))).text.trim() }.getOrDefault("")
            if (text.count { it.isLetterOrDigit() } < 3 || text.none { it.isDigit() }) continue
            val match = if (entries.isEmpty()) null else matchSample(mapOf(source to text.lines() + text.replace('\n', ' ')), entries)
            val score = (match?.score ?: 0.0) * 1000 + text.count { it.isLetterOrDigit() }
            if (score > bestScore) { bestScore = score; best = Label(text, source, match, ByteArray(0)) }
        }
        return best?.copy(cropJpeg = jpegBytes(downscale(m, 640.0), 80))
    }

    private fun toBitmap(m: Mat): Bitmap {
        val rgba = Mat().also { Imgproc.cvtColor(m, it, Imgproc.COLOR_BGR2RGBA) }
        val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bmp); rgba.release()
        return bmp
    }

    companion object {
        fun downscale(m: Mat, maxSide: Double): Mat {
            val s = maxSide / max(m.cols(), m.rows())
            if (s >= 1) return m
            return Mat().also { Imgproc.resize(m, it, Size(m.cols() * s, m.rows() * s), 0.0, 0.0, Imgproc.INTER_AREA) }
        }

        fun jpegBytes(m: Mat, quality: Int = 90): ByteArray {
            val buf = MatOfByte()
            Imgcodecs.imencode(".jpg", m, buf, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality))
            return buf.toArray().also { buf.release() }
        }
    }
}
