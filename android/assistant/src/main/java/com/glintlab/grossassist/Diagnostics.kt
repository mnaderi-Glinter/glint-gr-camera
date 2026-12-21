package com.glintlab.grossassist

import com.glintlab.grosscam.core.assist.AssistRow
import com.glintlab.grosscam.core.assist.Card
import java.io.File

/**
 * Live numbers for testing the station: how reliably each card side is detected, how big the card
 * looks to the camera, how much movement there is. Shown on screen with the Diagnostics button.
 */
class Diagnostics(private val windowMs: Long = 10_000) {
    private data class Frame(val t: Long, val r: Vision.CardReading, val motion: Double)
    private val frames = ArrayDeque<Frame>()

    @Synchronized
    fun add(now: Long, r: Vision.CardReading, motion: Double) {
        frames.addLast(Frame(now, r, motion))
        while (frames.isNotEmpty() && now - frames.first().t > windowMs) frames.removeFirst()
    }

    /** Share of frames in the last [ms] where [card] was detected, 0..1. */
    @Synchronized
    fun rate(card: Card, now: Long, ms: Long = windowMs): Double {
        val f = frames.filter { now - it.t <= ms }
        return if (f.isEmpty()) 0.0 else f.count { it.r.card == card }.toDouble() / f.size
    }

    @Synchronized
    fun cardSidePx(now: Long, ms: Long = 3_000): Double =
        frames.filter { now - it.t <= ms && it.r.cardSidePx > 0 }.map { it.r.cardSidePx }.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }

    @Synchronized
    fun motion(now: Long, ms: Long = 1_500): Double = frames.filter { now - it.t <= ms }.maxOfOrNull { it.motion } ?: 0.0

    @Synchronized
    fun text(now: Long, trigger: String, extra: String): String {
        val last = frames.lastOrNull()
        val fps = frames.size * 1000.0 / windowMs
        return buildString {
            appendLine("Card seen (last 10 s): Assist ${pct(rate(Card.ASSIST, now))} · Off ${pct(rate(Card.OFF, now))} · none ${pct(rate(Card.NONE, now))}")
            appendLine("Card marker size: ${cardSidePx(now).toInt()} px " + sizeHint(cardSidePx(now)) +
                "  · ids now: ${last?.r?.ids?.joinToString()?.ifEmpty { "-" } ?: "-"}")
            appendLine("Movement: ${"%.3f".format(motion(now))} (offer above 0.020) · ${"%.1f".format(fps)} frames/s · detect ${last?.r?.ms ?: 0} ms @ ${last?.r?.frameW ?: 0} px")
            appendLine("Trigger: $trigger")
            append(extra)
        }
    }

    companion object {
        fun pct(v: Double) = "${(v * 100).toInt()}%"
        fun sizeHint(px: Double) = when {
            px <= 0 -> ""
            px < 25 -> "(too small: bring the card closer or zoom in)"
            px < 40 -> "(small: may flicker)"
            else -> "(good)"
        }
    }
}

/** Plain-text event log on the phone (no audio, no images), for sharing after a test. */
class EventLog(dir: File) {
    val file = File(dir, "events.log")

    @Synchronized
    fun add(what: String) {
        file.appendText("${AssistRow.time(System.currentTimeMillis())}  $what\n")
        if (file.length() > 400_000) file.writeText(file.readLines().takeLast(2000).joinToString("\n") + "\n")
    }

    fun tail(n: Int = 200): String = runCatching { file.readLines().takeLast(n).joinToString("\n") }.getOrDefault("")
}
