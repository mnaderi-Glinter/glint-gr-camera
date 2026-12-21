package com.glintlab.grosscam.core.assist

import com.glintlab.grosscam.core.TissuePiece
import nu.pattern.OpenCV
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudModelTest {
    @Test fun sendsTokenAndParses() {
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody("""{"text":"{\"intent\":\"measure\",\"sample_id\":null,\"dims_mm\":[12,8]}"}"""))
            val m = CloudModel(s.url("/infer").toString(), { "tok123" })
            val i = m.intent("size this up", "MENU")!!
            assertEquals("measure", i.intent); assertEquals(listOf(12.0, 8.0), i.dims)
            val req = s.takeRequest()
            assertEquals("Bearer tok123", req.getHeader("Authorization"))
            val body = JSONObject(req.body.readUtf8())
            assertTrue(body.has("system") && body.has("prompt") && body.has("max_tokens"))
        }
    }

    @Test fun failuresFallBack() {
        assertIs<CloudModel.Reply.Failed>(CloudModel("http://localhost:1/x", { null }).ask("s", "p"))
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setResponseCode(403))
            assertEquals(CloudModel.Reply.Failed("device token rejected (403)"), CloudModel(s.url("/").toString(), { "bad" }).ask("s", "p"))
        }
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody("{}").setBodyDelay(3, java.util.concurrent.TimeUnit.SECONDS))
            val r = CloudModel(s.url("/").toString(), { "t" }, timeoutMs = 500).ask("s", "p")
            assertEquals(CloudModel.Reply.Failed("timed out"), r)
        }
        assertNull(CloudModel("x", { "t" }).parseIntent("no json here"))
        assertEquals("hi", CloudModel("x", { "t" }).textOf("""{"output":{"text":"hi"}}"""))
    }
}

class QcOverlayTest {
    @Test fun drawsCyanAndOrange() {
        OpenCV.loadLocally()
        val ppm = 5.0
        val img = Mat(1500, 2000, CvType.CV_8UC3, Scalar(80.0, 85.0, 80.0))
        val c = MatOfPoint(Point(800.0, 700.0), Point(1000.0, 700.0), Point(1000.0, 800.0), Point(800.0, 800.0))
        Imgproc.fillConvexPoly(img, c, Scalar(120.0, 120.0, 200.0))
        val piece = TissuePiece(40.0, 20.0, 800.0, c)
        val info = QcOverlay.Info("26-341", "26-341-98787", "2026-12-21 10:00", "Anna")
        val out = QcOverlay.draw(img, ppm, listOf(piece), listOf(41.0, 19.0, 3.0), info)
        fun count(col: Scalar): Int {
            var n = 0
            val px = ByteArray(3)
            for (y in 0 until out.rows() step 2) for (x in 0 until out.cols() step 2) {
                out.get(y, x, px)
                if ((0..2).all { kotlin.math.abs((px[it].toInt() and 0xff) - col.`val`[it]) < 10 }) n++
            }
            return n
        }
        assertTrue(count(QcOverlay.CYAN) > 200, "cyan drawn")
        assertTrue(count(QcOverlay.ORANGE) > 100, "orange drawn")
        // The original is untouched.
        val p = ByteArray(3); img.get(10, 10, p); assertEquals(80, p[0].toInt() and 0xff)
        val j = JSONObject(QcOverlay.json(listOf(piece), listOf(41.0, 19.0, 3.0), info, ppm))
        assertEquals(3.0, j.getJSONObject("user").getDouble("thicknessMm"))
    }
}
