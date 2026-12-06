package com.glintlab.grosscam.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MatchingTest {
    private val entries = listOf(
        SampleEntry("26-436_G1-58_L", listOf("G1-58_L", "58")),
        SampleEntry("26-436_G1-55_L", listOf("G1-55_L", "55")),
        SampleEntry("26-436_G2-61_L", listOf("G2-61_L", "61")),
        SampleEntry("26-341_HE_105514_LNG", listOf("105514", "1193047B")),
    )

    @Test fun epredia() = assertEquals("26-436-TYR-G1-58-L", normalize("\$26-436 TYR!@G1-58_L"))

    @Test fun cassetteExact() {
        val r = matchSample(mapOf("cassette" to listOf("26-436 TYR | G1-58_L")), entries)
        assertEquals(MatchStatus.MATCHED, r.status); assertEquals("26-436_G1-58_L", r.sampleId); assertEquals("cassette", r.source)
    }

    @Test fun barcodeBeatsContainer() {
        val r = matchSample(mapOf("barcode" to listOf("26-341_HE_105514_LNG"), "container" to listOf("Case 105514 lung")), entries)
        assertEquals(MatchStatus.MATCHED, r.status); assertEquals("barcode", r.source)
    }

    @Test fun conflict() {
        val r = matchSample(mapOf("cassette" to listOf("G1-58_L"), "container" to listOf("G2-61 L")), entries)
        assertEquals(MatchStatus.CONFLICT, r.status); assertEquals(listOf("26-436_G2-61_L"), r.alternatives)
    }

    @Test fun handwritingFold() {
        val r = matchSample(mapOf("container" to listOf("G1-5B_L")), entries)
        assertTrue(r.status == MatchStatus.FUZZY || r.status == MatchStatus.AMBIGUOUS)
        assertTrue("26-436_G1-58_L" in (r.alternatives + r.sampleId))
    }

    @Test fun shortAliasNotInsideLongerNumber() =
        assertNotEquals(MatchStatus.MATCHED, matchSample(mapOf("container" to listOf("animal 558")), entries).status)

    @Test fun dictated() {
        val r = matchSample(mapOf("dictated" to listOf("G1 dash 58 underscore L")), entries)
        assertEquals(MatchStatus.MATCHED, r.status); assertEquals("26-436_G1-58_L", r.sampleId)
    }

    @Test fun unmatched() {
        assertEquals(MatchStatus.UNMATCHED, matchSample(mapOf("container" to listOf("xyz")), entries).status)
        assertEquals(MatchStatus.UNMATCHED, matchSample(mapOf("cassette" to listOf("G1-58_L")), emptyList()).status)
    }
}
