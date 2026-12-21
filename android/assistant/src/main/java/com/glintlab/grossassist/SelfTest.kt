package com.glintlab.grossassist

import com.glintlab.grosscam.core.assist.Card
import com.glintlab.grosscam.core.assist.CloudModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Guided station test, spoken and on screen. Each step says what to do, measures what the phone
 * sees or hears, and records PASS / CHECK / FAIL with numbers. Ends with a report to share.
 */
class SelfTest(private val host: Host) {
    interface Host {
        fun instruct(text: String)                 // speak (no mic) + show on screen
        fun diagnostics(): Diagnostics
        fun triggerCard(): Card
        suspend fun still(): File?
        fun vision(): Vision
        fun prefs(): Prefs
        fun tokens(): TokenStore
        fun entriesCount(): Int
        fun pendingCount(): Int
        fun signedIn(): String?                    // null = ok, else why not
        fun listenOnce(windowMs: Long): CompletableDeferred<String?>
    }

    private val lines = mutableListOf<String>()
    private fun log(status: String, step: String, detail: String) { lines += "$status  $step: $detail" }

    suspend fun run(): String {
        lines.clear()
        lines += "Glint Grossing Assistant self-test"
        lines += "Project ${host.prefs().project.ifEmpty { "(none)" }}, zoom ${host.prefs().zoom}, mic window ${host.prefs().micWindowSec} s"

        cardSide(Card.ASSIST, "green ASSIST")
        cardSide(Card.OFF, "red OFF")
        noCard()
        movement()
        speech()
        table()
        label()
        cloud()
        storage()

        val fails = lines.count { it.startsWith("FAIL") }; val checks = lines.count { it.startsWith("CHECK") }
        lines += ""
        lines += "Result: ${if (fails == 0 && checks == 0) "all passed" else "$fails failed, $checks to check"}"
        host.instruct("Self-test finished. ${if (fails == 0) "No failures." else "$fails steps failed."} The report is on the screen.")
        return lines.joinToString("\n")
    }

    private suspend fun cardSide(card: Card, name: String) {
        host.instruct("Show the $name side of the card to the camera, where it will normally stand, and hold it still.")
        val start = System.currentTimeMillis()
        val first = withTimeoutOrNull(20_000) {
            while (host.diagnostics().rate(card, System.currentTimeMillis(), 1_000) == 0.0) delay(200)
            System.currentTimeMillis()
        }
        if (first == null) {
            log("FAIL", "Card $name", "not detected in 20 s. Marker looked ${host.diagnostics().cardSidePx(System.currentTimeMillis()).toInt()} px. " +
                "Check: card facing the camera, no glare, marker at least ~4 cm, zoom.")
            return
        }
        delay(5_000)
        val now = System.currentTimeMillis()
        val rate = host.diagnostics().rate(card, now, 5_000)
        val px = host.diagnostics().cardSidePx(now)
        val switched = host.triggerCard() == card
        val status = when { rate >= 0.8 && switched -> "PASS"; rate >= 0.4 -> "CHECK"; else -> "FAIL" }
        log(status, "Card $name", "first seen after ${(first - start) / 100 / 10.0} s, seen in ${Diagnostics.pct(rate)} of frames over 5 s, " +
            "marker ${px.toInt()} px ${Diagnostics.sizeHint(px)}, app state ${host.triggerCard().name.lowercase()}")
    }

    private suspend fun noCard() {
        host.instruct("Now take the card out of view.")
        val gone = withTimeoutOrNull(15_000) { while (host.triggerCard() != Card.NONE) delay(250); true } ?: false
        val stray = host.diagnostics().rate(Card.ASSIST, System.currentTimeMillis(), 3_000)
        log(if (gone && stray == 0.0) "PASS" else "FAIL", "No card", if (gone) "app switched to no card" else "app still thinks a card is there")
    }

    private suspend fun movement() {
        host.instruct("Keep your hands away from the table for five seconds.")
        delay(5_000)
        val still = host.diagnostics().motion(System.currentTimeMillis(), 4_000)
        host.instruct("Now move your hand over the table, like you are working.")
        delay(4_000)
        val moving = host.diagnostics().motion(System.currentTimeMillis(), 3_500)
        val ok = still < 0.02 && moving >= 0.02
        log(if (ok) "PASS" else "CHECK", "Movement", "still ${"%.3f".format(still)}, moving ${"%.3f".format(moving)} (needs still < 0.020 <= moving)" +
            if (still >= 0.02) ". Something moves when nobody works (screen, fan, flicker light?)" else "")
    }

    private suspend fun speech() {
        host.instruct("After this, say: sample one two three four five.")
        delay(400)
        val heard = host.listenOnce(10_000).await()
        val digits = heard.orEmpty().filter { it.isDigit() }
        val status = when { heard == null -> "FAIL"; digits.contains("12345") -> "PASS"; else -> "CHECK" }
        log(status, "Speech", if (heard == null) "nothing heard in 10 s (mic permission? too far? noise?)" else "heard \"$heard\"")
    }

    private suspend fun table() {
        host.instruct("Put a cassette in the middle of the table and move your hands away.")
        delay(4_000)
        val f = host.still() ?: run { log("FAIL", "Table", "camera did not take a picture"); return }
        val shot = withContext(Dispatchers.Default) { host.vision().analyse(f, host.prefs().layout(), emptyList(), readLabels = false, measure = true) }
        f.delete(); shot.release()
        if (shot.markers.size < 4) {
            log("FAIL", "Table markers", "found ${shot.markers.size} of 4 (${shot.markers.joinToString().ifEmpty { "none" }}). Check all four corners are in view and not covered.")
            return
        }
        log(if (shot.fitMm in 0.0..2.0) "PASS" else "CHECK", "Table markers", "all 4, fit ${"%.1f".format(shot.fitMm)} mm")
        val cassette = shot.objects.firstOrNull { it.startsWith("cassette") }
        log(if (cassette != null) "PASS" else "CHECK", "Objects", (shot.objects.ifEmpty { listOf("nothing found") }).joinToString("; ") +
            if (cassette != null) " (a cassette is about 41 x 28 mm)" else ". No cassette recognised.")
    }

    private suspend fun label() {
        host.instruct("Hold a labelled cassette or slide in view, label up, for a few seconds.")
        delay(3_000)
        val f = host.still() ?: run { log("FAIL", "Label", "camera did not take a picture"); return }
        val shot = withContext(Dispatchers.Default) { host.vision().analyse(f, host.prefs().layout(), emptyList(), readLabels = true, measure = false) }
        f.delete(); shot.release()
        val l = shot.labels.firstOrNull()
        log(if (l != null) "PASS" else "FAIL", "Label",
            l?.let { "read \"${it.text.replace('\n', ' ').take(60)}\" from ${it.source}" } ?: "no readable text (${shot.seen.ifEmpty { shot.failure ?: "nothing seen" }})")
        log(if (host.entriesCount() > 0) "PASS" else "CHECK", "Sample list", "${host.entriesCount()} sample IDs loaded for this project" +
            if (host.entriesCount() == 0) " (set the project in Settings and sign in)" else "")
    }

    private suspend fun cloud() {
        if (!host.tokens().isSet()) { log("CHECK", "Cloud model", "no device token set"); return }
        val t0 = System.currentTimeMillis()
        val tk = host.tokens()
        val r = withContext(Dispatchers.IO) { CloudModel(host.prefs().endpoint, { tk.get() }).ask("Reply with the single word OK.", "ping", maxTokens = 5) }
        val ms = System.currentTimeMillis() - t0
        when (r) {
            is CloudModel.Reply.Ok -> log(if (ms < 5_000) "PASS" else "CHECK", "Cloud model", "answered in $ms ms")
            is CloudModel.Reply.Failed -> log("FAIL", "Cloud model", r.reason)
        }
    }

    private suspend fun storage() {
        val why = withContext(Dispatchers.IO) { host.signedIn() }
        log(if (why == null) "PASS" else "CHECK", "Google", why ?: "signed in")
        log(if (host.pendingCount() == 0) "PASS" else "CHECK", "Not synced", "${host.pendingCount()} records waiting to upload")
    }
}
