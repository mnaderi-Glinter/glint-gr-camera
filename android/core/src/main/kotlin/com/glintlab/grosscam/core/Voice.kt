package com.glintlab.grosscam.core

/**
 * Spoken commands. "project 26 436" / "26-436" -> project; "sample ID is 12345" / "sample 12345" -> sample ID;
 * "capture" / "take a picture" -> capture. Without a keyword, a 2-digit + 3-digit number with a pause or dash
 * between is a project; anything else is a sample ID.
 */
object Voice {
    sealed class Command {
        data class Project(val id: String) : Command()
        data class Sample(val id: String) : Command()
        object Capture : Command()
        object Retake : Command()
        object Skip : Command()
        object Unknown : Command()
    }

    private val WORDS = mapOf("zero" to "0", "oh" to "0", "one" to "1", "two" to "2", "to" to "2", "too" to "2", "three" to "3",
        "four" to "4", "for" to "4", "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9")
    private val PROJECT_RE = Regex("""\b(\d{2})\s*[- ]\s*(\d{3})\b""")

    fun parse(said: String): Command {
        val raw = said.trim().lowercase().replace(Regex("[.,!?]"), " ").replace(Regex("\\s+"), " ").trim()
        if (raw.isEmpty()) return Command.Unknown
        if (raw in setOf("capture", "take picture", "take a picture", "take photo", "take a photo", "photo", "picture", "shoot")) return Command.Capture
        if (raw in setOf("retake", "again", "cancel", "delete", "discard")) return Command.Retake
        if (raw in setOf("skip", "save", "no id", "no i d", "unknown")) return Command.Skip
        val digits = raw.split(" ").joinToString(" ") { WORDS[it] ?: it }
        Regex("""^(?:the )?(?:project|study)(?: id| number)?(?: is)? (.+)$""").find(digits)?.let { m ->
            val d = m.groupValues[1].filter { it.isDigit() }
            return if (d.length == 5) Command.Project("${d.take(2)}-${d.drop(2)}") else Command.Unknown
        }
        Regex("""^(?:the )?sample(?: id| i d| number)?(?: is)? (.+)$""").find(digits)?.let { m ->
            return Command.Sample(normalizeSpoken(joinDigits(m.groupValues[1])))
        }
        PROJECT_RE.matchEntire(digits)?.let { return Command.Project("${it.groupValues[1]}-${it.groupValues[2]}") }
        return Command.Sample(normalizeSpoken(joinDigits(digits)))
    }

    /** "1 2 3 4 5" -> "12345" (speech recognisers often space out digits). */
    private fun joinDigits(s: String) = s.replace(Regex("""(?<=\d) (?=\d)"""), "")
}
