package com.glintlab.grosscam.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GoogleRestTest {
    private lateinit var server: MockWebServer
    private lateinit var g: GoogleRest

    @BeforeTest fun setUp() {
        server = MockWebServer(); server.start()
        val base = server.url("/").toString().trimEnd('/')
        g = GoogleRest({ "tok" }, driveBase = base, sheetsBase = base)
    }
    @AfterTest fun tearDown() = server.shutdown()

    private fun reply(json: String) = server.enqueue(MockResponse().setBody(json))

    @Test fun folderIsReusedWhenFound() {
        reply("""{"files":[{"id":"F1","name":"26-101","webViewLink":"L"}]}""")
        val f = g.getOrCreateFolder("P'1", "26-101")
        assertEquals("F1", f.id)
        val r = server.takeRequest()
        assertEquals("Bearer tok", r.getHeader("Authorization"))
        val q = r.requestUrl!!.queryParameter("q")!!
        assertTrue(q.contains("'P\\'1' in parents") && q.contains("name = '26-101'"), q)
        assertEquals("true", r.requestUrl!!.queryParameter("supportsAllDrives"))
    }

    @Test fun folderIsCreatedWhenMissing() {
        reply("""{"files":[]}"""); reply("""{"id":"F2","name":"x","webViewLink":"L2"}""")
        assertEquals("F2", g.getOrCreateFolder("P", "x").id)
        server.takeRequest()
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertTrue(r.body.readUtf8().contains("application/vnd.google-apps.folder"))
    }

    @Test fun uploadIsMultipart() {
        reply("""{"id":"I1","name":"a.jpg","webViewLink":"L"}""")
        g.upload("F", "a.jpg", byteArrayOf(1, 2, 3))
        val r = server.takeRequest()
        assertEquals("/upload/drive/v3/files", r.requestUrl!!.encodedPath)
        assertEquals("multipart", r.requestUrl!!.queryParameter("uploadType"))
        assertTrue(r.getHeader("Content-Type")!!.startsWith("multipart/related"))
    }

    @Test fun appendRowReturnsRowNumber() {
        reply("""{"updates":{"updatedRange":"'Grossing'!A7:U7"}}""")
        assertEquals(7, g.appendRow("S1", "Grossing", listOf("1", "x")))
        val r = server.takeRequest()
        assertEquals("/v4/spreadsheets/S1/values/'Grossing'!A1:append", r.requestUrl!!.encodedPath.let { java.net.URLDecoder.decode(it, "UTF-8") })
        assertEquals("USER_ENTERED", r.requestUrl!!.queryParameter("valueInputOption"))
    }

    @Test fun readEntriesAndNextCapture() {
        reply("""{"sheets":[{"properties":{"title":"Glint IDs"}}]}""")
        reply("""{"values":[["26-341-98787","R12"],[""],["26-341-98788"]]}""")
        val e = g.readEntries("S", "Glint IDs")
        assertEquals(listOf(SampleEntry("26-341-98787", listOf("R12")), SampleEntry("26-341-98788")), e)
        server.takeRequest()
        assertEquals("/v4/spreadsheets/S/values/'Glint IDs'!A2:Z",
            java.net.URLDecoder.decode(server.takeRequest().requestUrl!!.encodedPath, "UTF-8"))
        reply("""{"values":[["Capture #"],["3"],["12"],["x"]]}""")
        assertEquals(13, g.nextCaptureNumber("S", "Grossing"))
    }

    @Test fun rowHasHeaderWidthAndFormulaSafety() {
        val v = Row.values(Row.Capture(4, cassetteText = "=CMD()", folderLink = "https://x"))
        assertEquals(Row.HEADER.size, v.size)
        assertEquals("'=CMD()", v[1])
        assertTrue(v[13].startsWith("=HYPERLINK("))
    }
}
