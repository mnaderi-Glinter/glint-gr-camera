package com.glintlab.grosscam

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.glintlab.grosscam.core.Kind
import com.glintlab.grosscam.core.Measure
import com.glintlab.grosscam.core.Scene
import com.glintlab.grosscam.core.SceneResult
import com.glintlab.grosscam.core.SampleEntry
import com.glintlab.grosscam.core.TableLayout
import com.glintlab.grosscam.core.TissueResult
import com.glintlab.grosscam.core.matchSample
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import kotlin.math.max

/**
 * Everything runs on the phone: OpenCV finds the four table markers, flattens the work area,
 * finds and sorts objects (tissue, cassette, slide, container, glove, instrument) and measures tissue; ML Kit (on-device, offline) reads label text and barcodes.
 */
class Analyzer(private val context: Context) {

    data class Result(
        /** Text found on cassettes (col B), slides (col C), containers and other labels (col D). */
        val zoneText: Map<String, String>,
        val barcodes: List<String>,
        val tissue: TissueResult?,
        val tissueJpeg: ByteArray?,
        val annotatedJpeg: ByteArray?,
        val flags: List<String>,
        /** e.g. "2 tissue, 1 cassette, 1 slide" */
        val objectsSeen: String = "",
        /** One line per step (markers, objects, text, barcodes), starting with ✓ or ✗, for the screen. */
        val report: List<String> = emptyList(),
        /** Small preview for the screen when there is no annotated image. */
        val previewJpeg: ByteArray? = null,
    ) {
        /** Reads for matching, keyed by source name (see SOURCE_TRUST). */
        fun reads(dictated: String? = null): Map<String, List<String>> = buildMap {
            if (barcodes.isNotEmpty()) put("barcode", barcodes)
            zoneText.forEach { (k, v) -> if (v.isNotBlank()) put(k, v.lines().filter { it.isNotBlank() } + v.replace('\n', ' ')) }
            if (!dictated.isNullOrBlank()) put("dictated", listOf(dictated))
        }
    }

    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val barcode = BarcodeScanning.getClient()

    /** Blocking; background thread. */
    fun analyze(jpeg: File, layout: TableLayout, entries: List<SampleEntry>, progress: (List<String>) -> Unit = {}): Result {
        val flags = mutableListOf<String>()
        val barcodes = linkedSetOf<String>()
        // Whole-frame barcode pass (barcodes can be anywhere, e.g. on the container).
        runCatching {
            Tasks.await(barcode.process(InputImage.fromFilePath(context, Uri.fromFile(jpeg))))
                .mapNotNullTo(barcodes) { it.rawValue?.trim()?.ifBlank { null } }
        }.onFailure { flags += "barcode read failed" }

        val bgr = Imgcodecs.imread(jpeg.absolutePath)   // applies EXIF rotation
        val report = mutableListOf<String>()
        report += "${if (bgr.empty()) "✗" else "✓"} Photo ${bgr.cols()} × ${bgr.rows()} px"
        try {
            val gray = Mat().also { Imgproc.cvtColor(bgr, it, Imgproc.COLOR_BGR2GRAY) }
            val markers = Measure.detectMarkers(gray)
            gray.release()
            val cal = Measure.calibrate(markers, layout)
            progress(report + (if (cal == null) "✗ Markers: not all 4 found" else "✓ Markers: all 4") + "… reading labels")
            val known = markers.keys.filter { it in 0..3 }.sorted()
            if (cal == null) {
                report += "✗ Markers: found ${known.size} of 4" + (if (known.isEmpty()) "" else " (${known.joinToString()})") +
                    ". No measuring; reading text from the whole photo."
                flags += "table markers not found: no measurement"
                val small = downscale(bgr, 4000.0)
                val text = readText(small, entries, "container")
                report += textLine("Text in whole photo", text)
                report += barcodeLine(barcodes)
                val preview = jpegBytes(downscale(bgr, 1600.0), 80)
                return Result(mapOf("container" to text), barcodes.toList(), null, null, null, flags, "", report, preview)
            }
            report += "✓ Markers: all 4" + if (cal.reprojectionErrorMm > 2.0) " (fit %.1f mm: check they are flat)".format(cal.reprojectionErrorMm) else ""
            if (cal.reprojectionErrorMm > 2.0) flags += "marker fit %.1f mm: check markers".format(cal.reprojectionErrorMm)
            // One work zone: find every object, then read text on each one at higher resolution.
            val work = Measure.warpZone(bgr, cal, layout.workArea(), layout.pxPerMm)
            val found = Scene.find(work, layout)
            progress(report + ("✓ I see: " + found.objects.groupingBy { it.kind }.eachCount().entries.joinToString { "${it.value} ${it.key.name.lowercase()}" }.ifBlank { "nothing" }) + "… reading labels")
            val texts = linkedMapOf("cassette" to mutableListOf<String>(), "slide" to mutableListOf(), "container" to mutableListOf())
            val unread = mutableListOf<String>()
            // Labels first, then the largest tissue-like blobs (a blob with printed text is a label, not tissue).
            val ocrSet = found.objects.filter { it.kind != Kind.GLOVE && it.kind != Kind.INSTRUMENT }
                .sortedWith(compareBy<com.glintlab.grosscam.core.SceneObject> { it.kind == Kind.TISSUE }.thenByDescending { it.areaMm2 })
                .take(MAX_OCR_OBJECTS).toSet()
            val objects = found.objects.map { o ->
                if (o !in ocrSet) return@map o
                val crop = Measure.warpZone(bgr, cal, o.boxMm(layout.pxPerMm), LABEL_PX_PER_MM)
                val source = when (o.kind) { Kind.CASSETTE -> "cassette"; Kind.SLIDE -> "slide"; else -> "container" }
                val text = readText(crop, entries, source)
                runCatching {
                    Tasks.await(barcode.process(InputImage.fromBitmap(toBitmap(crop), 0)))
                        .mapNotNullTo(barcodes) { it.rawValue?.trim()?.ifBlank { null } }
                }
                crop.release()
                val isLabel = text.count { it.isLetterOrDigit() } >= 3 && text.any { it.isDigit() }
                val obj = if (isLabel) Scene.withText(o) else o
                when (obj.kind) {
                    Kind.CASSETTE -> if (isLabel) texts.getValue("cassette") += text else unread += "cassette"
                    Kind.SLIDE -> if (isLabel) texts.getValue("slide") += text else unread += "slide"
                    Kind.CONTAINER, Kind.OTHER -> if (isLabel) texts.getValue("container") += text
                    else -> {}
                }
                obj
            }
            val counts = objects.groupingBy { it.kind }.eachCount().entries.joinToString { "${it.value} ${it.key.name.lowercase()}" }
            report += (if (objects.isEmpty()) "✗ Objects: none found between the markers" else "✓ Objects: $counts")
            for ((k, v) in texts) if (v.isNotEmpty()) report += textLine("Text on $k", v.joinToString(" | "))
            if (unread.isNotEmpty()) report += "✗ No readable text on: ${unread.joinToString()} (too small, blurred, glare, or facing away?)"
            // Nothing read on any object: try the whole work area once, in case a label wasn't picked out as an object.
            if (texts.values.all { it.isEmpty() }) {
                val wide = Measure.warpZone(bgr, cal, layout.workArea(), 8.0)
                val t = readText(wide, entries, "container"); wide.release()
                report += textLine("Text anywhere in the work area", t)
                if (t.isNotBlank()) texts.getValue("container") += t
            }
            report += barcodeLine(barcodes)
            val scene = SceneResult(objects, found.flags)
            val tissue = scene.tissue()
            val annotated = Scene.annotate(work, scene)
            val result = Result(texts.mapValues { it.value.joinToString(" | ") }, barcodes.toList(), tissue, jpegBytes(work),
                jpegBytes(annotated), flags + tissue.flags, counts, report)
            work.release(); annotated.release()
            return result
        } finally {
            bgr.release()
        }
    }

    private fun textLine(what: String, text: String) =
        if (text.isBlank()) "✗ $what: nothing readable" else "✓ $what: \"${text.replace('\n', ' ').take(80)}\""

    private fun barcodeLine(b: Collection<String>) =
        if (b.isEmpty()) "· Barcodes: none" else "✓ Barcodes: ${b.joinToString().take(80)}"

    /** OCR at 0/90/180/270 degrees (labels lie any way round); keep the reading that best fits the list. */
    private fun readText(zone: Mat, entries: List<SampleEntry>, source: String): String {
        val bmp = toBitmap(zone)
        var best = ""; var bestScore = -1.0
        for (rot in intArrayOf(0, 90, 180, 270)) {
            val text = runCatching { Tasks.await(ocr.process(InputImage.fromBitmap(bmp, rot))).text.trim() }.getOrDefault("")
            if (text.isEmpty()) continue
            val m = matchSample(mapOf(source to text.lines() + text.replace('\n', ' ')), entries)
            val alnum = text.count { it.isLetterOrDigit() }.toDouble()
            val score = m.score * 1000 + alnum
            if (score > bestScore) { best = text; bestScore = score }
        }
        return best
    }

    private fun toBitmap(m: Mat): Bitmap {
        val rgba = Mat().also { Imgproc.cvtColor(m, it, Imgproc.COLOR_BGR2RGBA) }
        val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bmp); rgba.release()
        return bmp
    }

    private fun downscale(m: Mat, maxSide: Double): Mat {
        val s = maxSide / max(m.cols(), m.rows())
        if (s >= 1) return m
        return Mat().also { Imgproc.resize(m, it, Size(m.cols() * s, m.rows() * s), 0.0, 0.0, Imgproc.INTER_AREA) }
    }

    companion object {
        /** Objects are cropped and flattened at 10 px/mm for OCR (camera gives ~8 px/mm at 3x zoom from 1 m). */
        const val LABEL_PX_PER_MM = 10.0
        const val MAX_OCR_OBJECTS = 15

        fun jpegBytes(m: Mat, quality: Int = 90): ByteArray {
            val buf = MatOfByte()
            Imgcodecs.imencode(".jpg", m, buf, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality))
            return buf.toArray().also { buf.release() }
        }
    }
}
