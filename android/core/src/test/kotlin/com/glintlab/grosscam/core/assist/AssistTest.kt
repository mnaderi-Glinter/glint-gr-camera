package com.glintlab.grosscam.core.assist

import com.glintlab.grosscam.core.MatchResult
import com.glintlab.grosscam.core.MatchStatus
import com.glintlab.grosscam.core.SampleEntry
import com.glintlab.grosscam.core.matchSample
import com.glintlab.grosscam.core.assist.Dialogue.Out
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeardTest {
    @Test fun yesNoQuiet() {
        assertEquals(Heard.Yes, HeardParser.parse("Yes."))
        assertEquals(Heard.Yes, HeardParser.parse("yes please"))
        assertEquals(Heard.No, HeardParser.parse("No"))
        assertEquals(Heard.Quiet, HeardParser.parse("Turn the mic off"))
        assertEquals(Heard.Quiet, HeardParser.parse("please be quiet"))
        assertEquals(Heard.Done, HeardParser.parse("that's all"))
    }

    @Test fun choices() {
        assertEquals(Heard.Choice(Heard.Option.MEASURE), HeardParser.parse("measure"))
        assertEquals(Heard.Choice(Heard.Option.RECORD_ID), HeardParser.parse("record sample ID"))
        assertEquals(Heard.Choice(Heard.Option.NOTE), HeardParser.parse("take a note"))
        assertEquals(Heard.Choice(Heard.Option.PHOTO), HeardParser.parse("take a photo"))
    }

    @Test fun operatorAndProject() {
        assertEquals(Heard.Operator("Anna"), HeardParser.parse("This is Anna"))
        assertEquals(Heard.Project("26-436"), HeardParser.parse("project 26 436"))
    }

    @Test fun dimensions() {
        assertEquals(listOf(12.0, 8.0, 3.0), HeardParser.dimensions("12 by 8 by 3"))
        assertEquals(listOf(12.5, 8.0), HeardParser.dimensions("12 point 5 by 8 millimetres"))
        assertEquals(listOf(15.0, 20.0), HeardParser.dimensions("1.5 by 2 centimeters"))
        assertEquals(listOf(12.0, 8.0, 3.0), HeardParser.dimensions("length 12 width 8 thickness 3"))
        assertEquals(listOf(12.0, 8.0), HeardParser.dimensions("twelve by eight".split(" ").joinToString(" ") { mapOf("twelve" to "12", "eight" to "8")[it] ?: it }))
        assertNull(HeardParser.dimensions("12345"))
        assertNull(HeardParser.dimensions("26 341 98787"))
        assertEquals(Heard.Dimensions(listOf(12.0, 8.0)), HeardParser.parse("twelve by eight"))
    }

    @Test fun readBack() {
        assertEquals("26, 436", ReadBack.project("26-436"))
        assertEquals("two six, dash, three four one, dash, nine eight seven eight seven", ReadBack.sampleId("26-341-98787"))
        assertEquals("G one, dash, five eight, dash, L", ReadBack.sampleId("G1-58_L"))
        assertEquals("12.5 by 8 millimetres", ReadBack.dims(listOf(12.5, 8.0)))
    }
}

class TriggerTest {
    @Test fun quietTwiceMeansAnHour() {
        val q = QuietRules()
        assertEquals(QuietRules.Result.MIC_CLOSED, q.onQuiet(0))
        assertTrue(q.canPrompt(1000))
        assertEquals(QuietRules.Result.QUIET_HOUR, q.onQuiet(3 * 60_000))
        assertFalse(q.canPrompt(30 * 60_000))
        assertTrue(q.canPrompt(3 * 60_000 + 60 * 60_000))
        // Far apart: just closes the mic each time.
        val q2 = QuietRules()
        q2.onQuiet(0)
        assertEquals(QuietRules.Result.MIC_CLOSED, q2.onQuiet(10 * 60_000))
    }

    @Test fun offerNeedsGreenCardAndActivity() {
        val t = Trigger()
        val q = QuietRules()
        var now = 0L
        fun step(card: Card, motion: Double) = t.onFrame(now, card, motion, q).also { now += 500 }
        // Activity without the card: nothing.
        repeat(10) { assertTrue(step(Card.NONE, 0.2).none { it is Trigger.Event.Offer }) }
        // Card shown, then activity sustained 1.5 s -> one offer.
        val events = (0 until 10).flatMap { step(Card.ASSIST, 0.2) }
        assertEquals(1, events.count { it is Trigger.Event.Offer })
        assertTrue(events.any { it == Trigger.Event.CardChanged(Card.ASSIST) })
    }

    @Test fun offCardNeverOffersAndWithdraws() {
        val t = Trigger(); val q = QuietRules()
        var now = 0L
        repeat(4) { t.onFrame(now, Card.ASSIST, 0.0, q); now += 500 }
        t.conversationStarted()
        val ev = (0 until 4).flatMap { t.onFrame(now, Card.OFF, 0.3, q).also { now += 500 } }
        assertTrue(Trigger.Event.Withdrawn in ev)
        t.conversationEnded(now)
        repeat(400) { assertTrue(t.onFrame(now, Card.OFF, 0.3, q).none { it is Trigger.Event.Offer }); now += 500 }
    }

    @Test fun forgottenCardRemindsOnce() {
        val t = Trigger(forgottenAfterMs = 10_000); val q = QuietRules()
        var now = 0L; var reminders = 0
        repeat(100) { reminders += t.onFrame(now, Card.ASSIST, 0.0, q).count { it is Trigger.Event.ForgottenCard }; now += 500 }
        assertEquals(1, reminders)
    }

    @Test fun motionScore() {
        val a = ByteArray(100) { 10 }
        val b = ByteArray(100) { if (it < 20) 100 else 10 }
        assertEquals(0.2, Motion.score(a, b))
        assertEquals(64 * 48, Motion.downsample(ByteArray(640 * 480), 640, 480, 640).size)
        assertEquals(Card.OFF, CardMarkers.fromIds(listOf(10, 11)))
        assertEquals(Card.ASSIST, CardMarkers.fromIds(listOf(0, 1, 10)))
    }
}

class DialogueTest {
    private val entries = listOf(SampleEntry("26-341-98787", listOf("98787")), SampleEntry("26-341-98788"))
    private val matcher: (String, String) -> MatchResult? = { src, text -> matchSample(mapOf(src to listOf(text)), entries) }
    private var now = 1_000_000L
    private fun dialogue() = Dialogue(matcher, QuietRules(), clock = { now })

    private fun List<Out>.said() = filterIsInstance<Out.Say>().joinToString(" | ") { it.text }
    private fun List<Out>.saved() = filterIsInstance<Out.Save>().map { it.record }

    @Test fun projectThenSampleIdWithReadBackAndYes() {
        val d = dialogue()
        assertTrue(d.offer().said().contains("assist"))
        assertTrue(d.heard("yes").said().contains("Which project"))
        assertTrue(d.heard("project 26 341").said().contains("26, 341. Is that right"))
        assertTrue(d.heard("yes").said().contains("What would you like"))
        val idPrompt = d.heard("sample ID")
        assertTrue(Out.WatchLabel in idPrompt)
        val readBack = d.heard("9 8 7 8 7")
        assertTrue(readBack.said().contains("two six, dash, three four one, dash, nine eight seven eight seven"), readBack.said())
        assertTrue(readBack.saved().isEmpty())   // nothing saved before "yes"
        val saved = d.heard("yes").saved().single()
        assertEquals("26-341-98787", saved.sampleId)
        assertEquals("26-341", saved.project)
        assertEquals(Record.Kind.SAMPLE_ID, saved.kind)
        assertEquals(now, saved.confirmedAt)
    }

    @Test fun noToReadBackDoesNotSave() {
        val d = dialogue(); d.project = "26-341"
        d.offer(); d.heard("record the sample"); d.heard("98788")
        val out = d.heard("no")
        assertTrue(out.saved().isEmpty())
        assertEquals(Dialogue.State.ID_WAIT, d.state)
        val timeout = d.heard("98787").let { d.micTimeout() }
        assertTrue(timeout.saved().isEmpty())
        assertTrue(timeout.said().contains("did not save"))
    }

    @Test fun labelFromCamera() {
        val d = dialogue(); d.project = "26-341"
        d.offer(); d.heard("sample id")
        val m = matchSample(mapOf("cassette" to listOf("26-341-98788")), entries)
        val out = d.labelRead(Dialogue.LabelRead("26-341-98788", "cassette", m, "ref1"))
        assertTrue(Out.StopWatchingLabel in out)
        val save = d.heard("yes").filterIsInstance<Out.Save>().single()
        assertEquals("ref1", save.ref); assertEquals("cassette", save.record.idSource)
    }

    @Test fun measureAiThenUserBothSaved() {
        val d = dialogue(); d.project = "26-341"
        d.offer()
        val m = d.heard("measure")
        assertTrue(Out.Measure in m && Out.StartWorking in m)
        val r = d.measured(Dialogue.Measured(listOf(12.3, 8.1), null, "ov"))
        assertTrue(Out.StopWorking in r)
        assertTrue(r.said().contains("12.3 by 8.1 millimetres"))
        val u = d.heard("12 by 8 by 3")
        assertTrue(u.said().contains("12 by 8 by 3 millimetres"))
        val rec = d.heard("yes").saved().single()
        assertEquals(listOf(12.3, 8.1), rec.aiDims)
        assertEquals(listOf(12.0, 8.0, 3.0), rec.userDims)
    }

    @Test fun measureFailureSaysWhy() {
        val d = dialogue(); d.project = "26-341"
        d.offer(); d.heard("measure")
        val r = d.measured(Dialogue.Measured(null, "the table markers are not all visible", null))
        assertTrue(r.said().contains("markers are not all visible"))
        d.heard("10 by 5")
        assertEquals(listOf(10.0, 5.0), d.heard("yes").saved().single().userDims)
    }

    @Test fun noteConfirmed() {
        val d = dialogue(); d.project = "26-341"
        d.offer(); d.heard("note")
        assertTrue(d.heard("Capsule intact, one cassette").said().contains("I heard: Capsule intact, one cassette"))
        assertEquals("Capsule intact, one cassette", d.heard("yes").saved().single().note)
    }

    @Test fun quietClosesMicAndSecondTimeQuietHour() {
        val q = QuietRules()
        val d = Dialogue(matcher, q, clock = { now })
        d.offer()
        val first = d.heard("be quiet")
        assertTrue(Out.CloseMic in first && Out.Ended in first)
        assertFalse(d.active)
        now += 60_000
        d.offer()
        assertTrue(d.heard("turn the mic off").said().contains("quiet for an hour"))
        assertFalse(q.canPrompt(now + 30 * 60_000))
    }

    @Test fun operatorTagging() {
        val d = dialogue(); d.project = "26-341"
        d.offer()
        assertTrue(d.heard("this is Anna").said().startsWith("Thank you, Anna"))
        d.heard("note"); d.heard("ok to process");
        assertEquals("Anna", d.heard("yes").saved().single().operator)
    }

    @Test fun unclearSpeechGoesToModelThenFallsBack() {
        val d = dialogue(); d.project = "26-341"
        d.offer()
        val out = d.heard("could you size up this liver for me")
        assertIs<Out.AskModel>(out.last())
        assertTrue(d.modelAnswer("measure").contains(Out.Measure))
        val d2 = dialogue(); d2.project = "26-341"; d2.offer(); d2.heard("blah blah blah blah blah")
        assertTrue(d2.modelAnswer(null).said().contains("didn't catch"))
    }

    @Test fun cardOffMidConversation() {
        val d = dialogue(); d.project = "26-341"
        d.offer(); d.heard("note"); d.heard("something")
        val out = d.withdrawn()
        assertTrue(out.saved().isEmpty()); assertTrue(out.said().contains("did not save"))
    }
}

class QueueTest {
    @Test fun addPendingSynced() {
        val dir = Files.createTempDirectory("q").toFile()
        val q = OfflineQueue(dir)
        val r = q.add(Record(kind = Record.Kind.MEASUREMENT, createdAt = 5, project = "26-341", aiDims = listOf(1.0, 2.0)),
            mapOf("photo" to byteArrayOf(1, 2, 3), "measurements" to "{}".toByteArray()))
        assertEquals(1, q.pendingCount())
        assertTrue(q.file(r, "photo")!!.exists())
        assertTrue(q.file(r, "measurements")!!.name.endsWith(".json"))
        // Survives a restart.
        val q2 = OfflineQueue(dir)
        assertEquals(r, q2.pending().single())
        q2.markSynced(r, mapOf("folder" to "https://drive/x"))
        assertEquals(0, OfflineQueue(dir).pendingCount())
        val row = AssistRow.values(OfflineQueue(dir).all().single())
        assertEquals(AssistRow.HEADER.size, row.size)
        assertTrue(row.any { it.contains("not for reporting") })
        assertTrue(row.any { it.startsWith("=HYPERLINK(\"https://drive/x\"") })
    }
}

class CardHysteresisTest {
    @Test fun briefMissesKeepTheCard() {
        val t = Trigger(); val q = QuietRules()
        var now = 0L
        repeat(4) { t.onFrame(now, Card.ASSIST, 0.0, q); now += 500 }
        assertEquals(Card.ASSIST, t.card)
        // Detection flickers: every other frame missed, for 10 s. Card stays Assist.
        repeat(20) { i -> t.onFrame(now, if (i % 2 == 0) Card.NONE else Card.ASSIST, 0.0, q); now += 500; assertEquals(Card.ASSIST, t.card) }
        // Gone for real: becomes NONE after ~6 s.
        repeat(10) { t.onFrame(now, Card.NONE, 0.0, q); now += 500 }
        assertEquals(Card.ASSIST, t.card)
        repeat(4) { t.onFrame(now, Card.NONE, 0.0, q); now += 500 }
        assertEquals(Card.NONE, t.card)
    }

    @Test fun flipToOffIsQuick() {
        val t = Trigger(); val q = QuietRules()
        var now = 0L
        repeat(4) { t.onFrame(now, Card.ASSIST, 0.0, q); now += 500 }
        repeat(3) { t.onFrame(now, Card.OFF, 0.0, q); now += 500 }
        assertEquals(Card.OFF, t.card)
        assertTrue(t.describe(now).startsWith("card=off"))
    }
}
