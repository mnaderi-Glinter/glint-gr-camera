package com.glintlab.grosscam.core.assist

import kotlin.math.abs

/**
 * Misa's quiet rules: "turn the mic off" / "be quiet" closes the mic at once; told twice within a few
 * minutes, the app doesn't prompt for an hour (and says so). Times are epoch milliseconds.
 */
class QuietRules(
    private val repeatWindowMs: Long = 5 * 60_000L,
    private val quietForMs: Long = 60 * 60_000L,
) {
    private var lastQuietAt = Long.MIN_VALUE / 2
    var quietUntil = 0L
        private set

    enum class Result { MIC_CLOSED, QUIET_HOUR }

    fun onQuiet(now: Long): Result {
        val second = now - lastQuietAt <= repeatWindowMs
        lastQuietAt = now
        if (second) { quietUntil = now + quietForMs; return Result.QUIET_HOUR }
        return Result.MIC_CLOSED
    }

    fun canPrompt(now: Long) = now >= quietUntil
    fun reset() { quietUntil = 0; lastQuietAt = Long.MIN_VALUE / 2 }
}

/** Which side of the flip card the camera sees. NONE = no card in view (treated as "off"). */
enum class Card { ASSIST, OFF, NONE }

/** ArUco ids printed on the two sides of the flip card (table markers use 0-3). */
object CardMarkers {
    const val ASSIST_ID = 10
    const val OFF_ID = 11

    /** Both sides seen at once (two cards, or a reflection): be safe and treat as off. */
    fun fromIds(ids: Collection<Int>): Card = when {
        OFF_ID in ids -> Card.OFF
        ASSIST_ID in ids -> Card.ASSIST
        else -> Card.NONE
    }
}

/** Fraction of pixels that changed between two small grayscale frames of the same size. */
object Motion {
    fun score(prev: ByteArray, cur: ByteArray, threshold: Int = 25): Double {
        if (prev.size != cur.size || cur.isEmpty()) return 0.0
        var n = 0
        for (i in cur.indices) if (abs((cur[i].toInt() and 0xff) - (prev[i].toInt() and 0xff)) > threshold) n++
        return n.toDouble() / cur.size
    }

    /** Average-pool a grayscale plane (row stride may exceed width) to `outW` x `outH`. */
    fun downsample(plane: ByteArray, width: Int, height: Int, rowStride: Int, outW: Int = 64, outH: Int = 48): ByteArray {
        val out = ByteArray(outW * outH)
        val bw = width / outW; val bh = height / outH
        if (bw == 0 || bh == 0) return out
        for (oy in 0 until outH) for (ox in 0 until outW) {
            var s = 0
            // Sample a 4x4 grid inside each block: plenty for motion, cheap on a 12 MP frame.
            for (sy in 0 until 4) for (sx in 0 until 4) {
                val y = oy * bh + sy * bh / 4; val x = ox * bw + sx * bw / 4
                s += plane[y * rowStride + x].toInt() and 0xff
            }
            out[oy * outW + ox] = (s / 16).toByte()
        }
        return out
    }
}

/**
 * Decides when to offer help. Consent comes from the flip card; activity (movement on the table)
 * says someone is working. Green card + sustained activity -> offer (unless quiet or just asked).
 * Green card but nothing happening for a long time -> it was probably left on: remind once, then
 * stand down until activity resumes.
 */
class Trigger(
    private val activityLevel: Double = 0.02,
    private val sustainMs: Long = 1_500,
    /** Don't offer again within this long after a conversation ends. */
    private val cooldownMs: Long = 90_000,
    private val forgottenAfterMs: Long = 20 * 60_000L,
    /** Card side must be seen this long before it counts (avoids flicker while it is flipped). */
    private val cardSettleMs: Long = 1_000,
    /** A card that was seen stays in force through misses (glare, a hand passing) for this long. */
    private val cardLostMs: Long = 6_000,
) {
    sealed class Event {
        object Offer : Event()
        /** Green card, no activity for a long time. */
        object ForgottenCard : Event()
        /** Card flipped to "Off" (or removed) while a conversation was running. */
        object Withdrawn : Event()
        data class CardChanged(val card: Card) : Event()
    }

    var card = Card.NONE
        private set
    private var seenCard = Card.NONE
    private var seenSince = 0L
    private var lastCardSeen = Long.MIN_VALUE / 2
    private var activeSince = -1L
    private var lastActivity = 0L
    private var lastConversationEnd = Long.MIN_VALUE / 2
    private var remindedForgotten = false
    private var lastOffer = Long.MIN_VALUE / 2
    var conversationOpen = false
        private set

    /** For the diagnostics screen. */
    fun describe(now: Long): String = buildString {
        append("card=").append(card.name.lowercase())
        if (seenCard != card) append(" (seeing ${seenCard.name.lowercase()} ${(now - seenSince) / 100 / 10.0}s)")
        append(if (activeSince >= 0) " · active ${(now - activeSince) / 100 / 10.0}s" else " · still")
        val cool = maxOf(lastConversationEnd, lastOffer) + cooldownMs - now
        if (cool > 0) append(" · cooldown ${cool / 1000}s")
        if (conversationOpen) append(" · talking")
    }

    fun conversationStarted() { conversationOpen = true }
    fun conversationEnded(now: Long) { conversationOpen = false; lastConversationEnd = now }

    /** Feed every analysed frame. */
    fun onFrame(now: Long, seen: Card, motion: Double, quiet: QuietRules): List<Event> {
        val events = ArrayList<Event>(2)
        // Missed detections don't count as "no card" until the card has been gone for cardLostMs.
        if (seen != Card.NONE) lastCardSeen = now
        val effective = if (seen == Card.NONE && now - lastCardSeen < cardLostMs) seenCard else seen
        if (effective != seenCard) { seenCard = effective; seenSince = now }
        val settle = if (seenCard == Card.NONE) 0 else cardSettleMs
        if (seenCard != card && now - seenSince >= settle) {
            card = seenCard
            events += Event.CardChanged(card)
            if (card == Card.ASSIST) { lastActivity = now; remindedForgotten = false }
            if (card != Card.ASSIST && conversationOpen) events += Event.Withdrawn
        }
        val active = motion >= activityLevel
        if (active) {
            if (activeSince < 0) activeSince = now
            lastActivity = now
            remindedForgotten = false
        } else activeSince = -1

        if (card != Card.ASSIST || conversationOpen) return events
        if (active && now - activeSince >= sustainMs && now - lastConversationEnd >= cooldownMs && now - lastOffer >= cooldownMs && quiet.canPrompt(now)) {
            activeSince = -1
            lastOffer = now
            events += Event.Offer
        } else if (!remindedForgotten && now - lastActivity >= forgottenAfterMs && quiet.canPrompt(now)) {
            remindedForgotten = true
            events += Event.ForgottenCard
        }
        return events
    }
}
