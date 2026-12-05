package com.glintlab.grosscam

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.glintlab.grosscam.core.Measure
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
 * Everything runs on the phone: OpenCV finds the four table markers, flattens the taped
 * zones and measures tissue; ML Kit (on-device, offline) reads label text and barcodes.
 */
class Analyzer(private val context: Context) {

    data class Result(
        /** Text per zone: cassette (col B), slide (col C), container (col D). */
        val zoneText: Map<String, String>,
        val barcodes: List<String>,
        val tissue: TissueResult?,
        val tissueJpeg: ByteArray?,
        val annotatedJpeg: ByteArray?,
        val flags: List<String>,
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
    fun analyze(jpeg: File, layout: TableLayout, entries: List<SampleEntry>): Result {
        val flags = mutableListOf<String>()
        val barcodes = linkedSetOf<String>()
        // Whole-frame barcode pass (barcodes can be anywhere, e.g. on the container).
        runCatching {
            Tasks.await(barcode.process(InputImage.fromFilePath(context, Uri.fromFile(jpeg))))
                .mapNotNullTo(barcodes) { it.rawValue?.trim()?.ifBlank { null } }
        }.onFailure { flags += "barcode read failed" }

        val bgr = Imgcodecs.imread(jpeg.absolutePath)   // applies EXIF rotation
        try {
            val gray = Mat().also { Imgproc.cvtColor(bgr, it, Imgproc.COLOR_BGR2GRAY) }
            val cal = Measure.findCalibration(gray, layout)
            gray.release()
            if (cal == null) {
                flags += "table markers not found: no measurement"
                val text = readText(downscale(bgr, 4000.0), entries, "container")
                return Result(mapOf("container" to text), barcodes.toList(), null, null, null, flags)
            }
            if (cal.reprojectionErrorMm > 2.0) flags += "marker fit %.1f mm: check markers".format(cal.reprojectionErrorMm)
            val zoneText = linkedMapOf<String, String>()
            for ((name, rect) in layout.labelZones()) {
                val zone = Measure.warpZone(bgr, cal, rect, LABEL_PX_PER_MM)
                zoneText[name] = readText(zone, entries, name)
                runCatching {
                    Tasks.await(barcode.process(InputImage.fromBitmap(toBitmap(zone), 0)))
                        .mapNotNullTo(barcodes) { it.rawValue?.trim()?.ifBlank { null } }
                }
                zone.release()
            }
            val tissueZone = Measure.warpZone(bgr, cal, layout.tissue, layout.pxPerMm)
            val tissue = Measure.measureTissue(tissueZone, layout.pxPerMm)
            val annotated = Measure.annotate(tissueZone, tissue)
            val result = Result(zoneText, barcodes.toList(), tissue, jpegBytes(tissueZone), jpegBytes(annotated), flags + tissue.flags)
            tissueZone.release(); annotated.release()
            return result
        } finally {
            bgr.release()
        }
    }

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
        /** Label zones are flattened at 10 px/mm for OCR (camera gives ~8 px/mm at 3x zoom from 1 m). */
        const val LABEL_PX_PER_MM = 10.0

        fun jpegBytes(m: Mat, quality: Int = 90): ByteArray {
            val buf = MatOfByte()
            Imgcodecs.imencode(".jpg", m, buf, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality))
            return buf.toArray().also { buf.release() }
        }
    }
}
