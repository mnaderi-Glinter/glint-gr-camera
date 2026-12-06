package com.glintlab.grosscam.core

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SampleListsTest {
    /** Layout copied from the 26-436 list (Sheet2), plus its notes tab. */
    private val tyra = listOf(
        Tab("Sheet1", listOf(listOf("", ""), listOf("", "Date:"), listOf("Group", "Animal ID"), listOf("1", "2"), listOf("1", "3"), listOf("2", "6"))),
        Tab("GLINT NOTES", listOf(listOf("GLINT NOTES"), listOf("Comments:", "Date Received:", "Format:", "Container:", "Date in EDTA"),
            listOf("Isolated femur per cassette", "11/20/26", "10% NBF", "Cassette", "11/21/26"))),
        Tab("Sheet2", listOf(listOf("GROUP", "TISSUE ID", "SIDE", "PROJECT ID", "Study ID", "Tissue ID", "Epredia Output")) +
            listOf("G1" to 58, "G1" to 60, "G2" to 61, "G3" to 68).map { (g, n) ->
                listOf(g, "$n", "L", "26-436", "26-436 TYR", "$g-${n}_L", "\$26-436 TYR!@$g-${n}_L")
            }),
    )

    @Test fun glintIdsFromEpredia() {
        val e = SampleLists.entries(tyra, "26-436")
        val ids = e.map { it.sampleId }
        assertTrue("26-436 TYR G1-58_L" in ids, ids.toString())
        val g158 = e.first { it.sampleId == "26-436 TYR G1-58_L" }
        assertTrue("G1-58_L" in g158.aliases, g158.aliases.toString())
        assertTrue(g158.aliases.none { it == "26-436 TYR" || it == "26-436" }, "shared study code must not be an alias")
        // a cassette reading "26-436 TYR" + "G1-58_L" matches exactly one sample
        val m = matchSample(mapOf("cassette" to listOf("26-436 TYR G1-58_L")), e)
        assertEquals(MatchStatus.MATCHED, m.status); assertEquals("26-436 TYR G1-58_L", m.sampleId)
        assertEquals("26-436 TYR G2-61_L", matchSample(mapOf("slide" to listOf("G2-61 L")), e).sampleId)
    }

    @Test fun animalNumbersWithTissue() {
        val heart = Tab("Heart", listOf(listOf("Company Name:", "", "Mammoth"), listOf("Ship Date", "", "11/16/2026"),
            listOf("Group ID", "Animal ID ", "Strain", "Test Article", "Date", "Timepoint", "Tissue", "Sex")) +
            (1..5).map { listOf("${(it + 1) / 2}", "$it", "DMSXL Het", "Vehicle", "11/11/2026", "5 Weeks", "Heart", "F") })
        val e = SampleLists.entries(listOf(heart), "26-474")
        assertEquals(listOf("1 Heart", "2 Heart", "3 Heart", "4 Heart", "5 Heart"), e.map { it.sampleId })
        assertEquals("3 Heart", matchSample(mapOf("container" to listOf("Mammoth 3 heart")), e).sampleId)
        // a bare "3" inside other text must not match
        assertEquals(MatchStatus.UNMATCHED, matchSample(mapOf("container" to listOf("Group 3 vehicle")), e).status)
    }

    @Test fun readsXlsx() {
        val bytes = xlsx(listOf("Sheet A" to listOf(listOf("Animal ID", "Tissue"), listOf("R12", "Liver"), listOf("R13", "Liver"))))
        val tabs = Xlsx.read(bytes)
        assertEquals("Sheet A", tabs[0].name)
        assertEquals(listOf("R12", "Liver"), tabs[0].rows[1])
        val e = SampleLists.entries(tabs, "26-999")
        assertEquals(listOf("R12 Liver", "R13 Liver"), e.map { it.sampleId })
        assertEquals("R12 Liver", matchSample(mapOf("container" to listOf("R12")), e).sampleId)
    }

    /** Smallest valid xlsx: shared strings for text, one number cell. */
    private fun xlsx(sheets: List<Pair<String, List<List<String>>>>): ByteArray {
        val strings = sheets.flatMap { it.second.flatten() }.distinct()
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            fun put(n: String, s: String) { z.putNextEntry(ZipEntry(n)); z.write(s.toByteArray()); z.closeEntry() }
            val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            val rns = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            put("xl/workbook.xml", """<workbook xmlns="$ns" xmlns:r="$rns"><sheets>""" +
                sheets.mapIndexed { i, s -> """<sheet name="${s.first}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" }.joinToString("") + "</sheets></workbook>")
            put("xl/_rels/workbook.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
                sheets.indices.joinToString("") { """<Relationship Id="rId${it + 1}" Target="worksheets/sheet${it + 1}.xml" Type="x"/>""" } + "</Relationships>")
            put("xl/sharedStrings.xml", """<sst xmlns="$ns">""" + strings.joinToString("") { "<si><t>$it</t></si>" } + "</sst>")
            sheets.forEachIndexed { i, s ->
                put("xl/worksheets/sheet${i + 1}.xml", """<worksheet xmlns="$ns"><sheetData>""" + s.second.mapIndexed { r, row ->
                    """<row r="${r + 1}">""" + row.mapIndexed { c, v -> """<c r="${'A' + c}${r + 1}" t="s"><v>${strings.indexOf(v)}</v></c>""" }.joinToString("") + "</row>"
                }.joinToString("") + "</sheetData></worksheet>")
            }
        }
        return bos.toByteArray()
    }
}
