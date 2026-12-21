package com.glintlab.grosscam.core.assist

import com.glintlab.grosscam.core.normalizeSpoken

/** What one spoken reply means. The dialogue decides which meanings it accepts in each state. */
sealed class Heard {
    object Yes : Heard()
    object No : Heard()
    /** "turn the mic off", "be quiet": close the mic at once. */
    object Quiet : Heard()
    /** "that's all", "no thanks", "done": end the session politely. */
    object Done : Heard()
    object Repeat : Heard()
    data class Choice(val option: Option) : Heard()
    /** "this is Anna" */
    data class Operator(val name: String) : Heard()
    data class Project(val id: String) : Heard()
    /** Dictated dimensions in mm, longest first as said (length, width, thickness?). */
    data class Dimensions(val mm: List<Double>) : Heard()
    /** Anything else: an ID, a note, or something only a language model can sort out. */
    data class Text(val text: String) : Heard()

    enum class Option { MEASURE, RECORD_ID, NOTE, PHOTO, SOMETHING_ELSE }
}

object HeardParser {
    private val NUM_WORDS = mapOf(
        "zero" to "0", "oh" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5",
        "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10", "eleven" to "11", "twelve" to "12",
        "thirteen" to "13", "fourteen" to "14", "fifteen" to "15", "sixteen" to "16", "seventeen" to "17",
        "eighteen" to "18", "nineteen" to "19", "twenty" to "20", "thirty" to "30", "forty" to "40", "fifty" to "50",
        "half" to "0.5",
    )

    private val QUIET = listOf(
        "turn the mic off", "turn off the mic", "turn the microphone off", "turn off the microphone", "mic off",
        "microphone off", "be quiet", "quiet", "stop listening", "shut up", "silence", "go away", "not now",
    )
    private val YES = setOf("yes", "yeah", "yep", "yup", "correct", "right", "that's right", "that is right", "confirm",
        "confirmed", "sure", "ok", "okay", "please", "yes please", "go ahead", "save", "save it", "affirmative", "exactly")
    private val NO = setOf("no", "nope", "wrong", "incorrect", "not right", "that's wrong", "that is wrong", "negative", "cancel")
    private val DONE = listOf("that's all", "that is all", "no thanks", "no thank you", "done", "i'm done", "we're done",
        "finished", "nothing", "nothing else", "goodbye", "bye", "all done", "end", "stop")
    private val REPEAT = setOf("repeat", "say again", "say that again", "what", "pardon", "sorry", "come again", "again")

    private val OPTIONS = listOf(
        Heard.Option.MEASURE to listOf("measure", "measurement", "size", "dimensions", "how big"),
        Heard.Option.RECORD_ID to listOf("record sample", "sample id", "sample", "record id", "id", "label", "record"),
        Heard.Option.NOTE to listOf("note", "transcribe", "dictate", "write"),
        Heard.Option.PHOTO to listOf("photo", "picture", "image", "capture", "take a picture"),
        Heard.Option.SOMETHING_ELSE to listOf("something else", "other", "else", "email", "send", "chat", "asana", "synaptima"),
    )

    fun clean(s: String) = s.lowercase().replace(Regex("""[,!?;:]|(?<!\d)\.|\.(?!\d)"""), " ").replace(Regex("\\s+"), " ").trim()

    /** Close-the-mic commands win in every state, so check these first. */
    fun isQuiet(said: String): Boolean {
        val t = clean(said)
        return QUIET.any { t == it || t.contains(it) && it.length > 6 }
    }

    fun parse(said: String): Heard {
        val t = clean(said)
        if (t.isEmpty()) return Heard.Text("")
        if (isQuiet(t)) return Heard.Quiet
        if (t in YES || YES.any { t.startsWith("$it ") && t.split(" ").size <= 3 }) return Heard.Yes
        if (t in NO || t.startsWith("no ") && t.split(" ").size <= 3) return Heard.No
        if (t in REPEAT) return Heard.Repeat
        if (DONE.any { t == it }) return Heard.Done
        Regex("""^(?:this is|i am|i'm|my name is|operator is|operator) ([a-z][a-z' -]{0,30})$""").find(t)?.let {
            return Heard.Operator(it.groupValues[1].split(" ").joinToString(" ") { w -> w.replaceFirstChar(Char::uppercase) })
        }
        val digits = t.split(" ").joinToString(" ") { NUM_WORDS[it] ?: it }
        Regex("""^(?:the )?(?:project|study)(?: id| number)?(?: is)? (.+)$""").find(digits)?.let { m ->
            val d = m.groupValues[1].filter(Char::isDigit)
            if (d.length == 5) return Heard.Project("${d.take(2)}-${d.drop(2)}")
        }
        dimensions(digits)?.let { return Heard.Dimensions(it) }
        if (t.split(" ").size <= 4) {
            for ((opt, words) in OPTIONS) if (words.any { w -> t == w || t.contains(w) }) return Heard.Choice(opt)
        }
        return Heard.Text(said.trim())
    }

    /**
     * "12 by 8 by 3", "length 12 width 8", "12 point 5 by 8 millimetres", "1.5 by 2 centimetres".
     * Needs "by"/"x" or a length/width keyword, so a sample ID made of digits is never read as a size.
     */
    fun dimensions(text: String): List<Double>? {
        var t = clean(text).replace(Regex("""(\d) point (\d)"""), "$1.$2").replace(" and a half", ".5")
        val cm = Regex("""\b(cm|centimet(er|re)s?)\b""").containsMatchIn(t)
        t = t.replace(Regex("""\b(mm|millimet(er|re)s?|cm|centimet(er|re)s?)\b"""), " ")
        val num = """(\d+(?:\.\d+)?)"""
        val byForm = Regex("""^(?:it's |it is |measures? |size )?$num(?: ?(?:by|x|times) ?$num)(?: ?(?:by|x|times) ?$num)?$""")
        val kw = Regex("""(length|long|width|wide|thickness|thick|depth|deep|height|high)""")
        val values: List<Double> = byForm.find(t.replace(Regex("\\s+"), " ").trim())?.groupValues?.drop(1)
            ?.filter { it.isNotEmpty() }?.map { it.toDouble() }
            ?: if (kw.containsMatchIn(t)) {
                val byKey = sortedMapOf<Int, Double>()
                Regex("""(length|width|thickness|depth|height)(?: is| of)? $num|$num (long|wide|thick|deep|high)""").findAll(t).forEach { m ->
                    val key = m.groupValues[1].ifEmpty { m.groupValues[4] }
                    val v = (m.groupValues[2].ifEmpty { m.groupValues[3] }).toDouble()
                    val slot = when (key) { "length", "long" -> 0; "width", "wide" -> 1; else -> 2 }
                    byKey[slot] = v
                }
                if (byKey.isEmpty()) return null
                byKey.values.toList()
            } else return null
        if (values.isEmpty() || values.any { it <= 0 || it > 500 }) return null
        return values.map { if (cm) it * 10 else it }
    }
}

/** How the app says things back, slowly enough to check. */
object ReadBack {
    private val DIGIT = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")

    /** "26-436" -> "26, 436" (project IDs are read as two numbers, which is how people say them). */
    fun project(id: String): String = id.split("-").joinToString(", ")

    /**
     * Sample IDs are spelled: digits one by one, letters one by one, separators as "dash".
     * "26-341-98787" -> "2 6, dash, 3 4 1, dash, 9 8 7 8 7".
     */
    fun sampleId(id: String): String {
        val norm = normalizeSpoken(id)
        return norm.split("-").filter { it.isNotEmpty() }.joinToString(", dash, ") { part ->
            part.map { c -> if (c.isDigit()) DIGIT[c - '0'] else c.toString() }.joinToString(" ")
        }
    }

    fun mm(v: Double): String = if (v == Math.floor(v)) v.toLong().toString() else "%.1f".format(java.util.Locale.US, v)

    fun dims(mm: List<Double>): String = mm.joinToString(" by ") { mm(it) } + " millimetres"
}
