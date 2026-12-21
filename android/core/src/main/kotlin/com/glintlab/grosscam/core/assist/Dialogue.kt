package com.glintlab.grosscam.core.assist

import com.glintlab.grosscam.core.MatchResult
import com.glintlab.grosscam.core.MatchStatus
import com.glintlab.grosscam.core.Voice
import com.glintlab.grosscam.core.normalizeSpoken

/**
 * The conversation, as a plain state machine (no Android): events go in, [Out] actions come back
 * for the app to carry out (speak, open/close the mic, run the camera, ask the cloud model, save).
 * Nothing is saved without a spoken "yes" to the read-back.
 */
class Dialogue(
    /** Match an ID read from a label or dictated against the project's sample list; null = no list loaded. */
    private val matcher: (source: String, text: String) -> MatchResult? = { _, _ -> null },
    private val quiet: QuietRules = QuietRules(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    sealed class Out {
        /** Speak; when [listen], open the mic for the listening window afterwards. */
        data class Say(val text: String, val listen: Boolean) : Out()
        object CloseMic : Out()
        /** Soft click-click sound, mic muted, until [StopWorking]. */
        object StartWorking : Out()
        object StopWorking : Out()
        /** Keep looking for a sample label; answer with [labelRead] (or nothing). */
        object WatchLabel : Out()
        object StopWatchingLabel : Out()
        /** Measure tissue now; answer with [measured]. */
        object Measure : Out()
        /** Take a gross photo now; answer with [photoTaken]. */
        object Photo : Out()
        /** Hard case: ask the cloud model what the operator meant; answer with [modelAnswer]. */
        data class AskModel(val said: String, val state: String) : Out()
        /** Save this record; `ref` names camera output (crop, photo, overlay) the app holds. */
        data class Save(val record: Record, val ref: String?) : Out()
        /** Conversation over (for the trigger's cooldown). */
        object Ended : Out()
    }

    enum class State { IDLE, OFFERED, ASK_PROJECT, CONFIRM_PROJECT, MENU, ID_WAIT, CONFIRM_ID, MEASURING, CONFIRM_MEASURE, MEASURE_USER, NOTE_WAIT, CONFIRM_NOTE, PHOTO }

    /** What the camera saw when it looked for a label. */
    data class LabelRead(val text: String, val source: String, val match: MatchResult?, val ref: String?)

    /** Camera measurement: dims (length, width mm) or why not, plus what is on the table. */
    data class Measured(val dims: List<Double>?, val failure: String?, val ref: String?)

    var state = State.IDLE
        private set
    var project = ""
    var operator = ""
    var sampleId = ""
        private set

    private var pendingProject = ""
    private var pendingId = ""
    private var pendingIdSource = ""
    private var pendingIdFlags = listOf<String>()
    private var pendingRef: String? = null
    private var pendingAi = listOf<Double>()
    private var pendingUser = listOf<Double>()
    private var pendingNote = ""
    private var afterProject: Heard.Option? = null
    private var lastPrompt = ""
    private var misunderstood = 0

    val active get() = state != State.IDLE

    // ---------------- events ----------------

    fun offer(): List<Out> {
        if (active) return emptyList()
        state = State.OFFERED
        return ask("Hello. Would you like me to assist with this " + (if (project.isEmpty()) "sample?" else "project, ${ReadBack.project(project)}?"))
    }

    fun forgottenCard(): List<Out> =
        if (active) emptyList() else listOf(Out.Say("The Assist card is still showing. Flip it to Off when you are finished.", false))

    /** The card was flipped to Off (or taken away) mid-conversation. */
    fun withdrawn(): List<Out> {
        if (!active) return emptyList()
        val unsaved = state in setOf(State.CONFIRM_ID, State.CONFIRM_MEASURE, State.CONFIRM_NOTE, State.MEASURE_USER)
        return end(if (unsaved) "Card is off. I did not save the last item." else "Card is off. Goodbye.")
    }

    /** The listening window closed without speech. */
    fun micTimeout(): List<Out> {
        if (!active) return emptyList()
        return when (state) {
            State.CONFIRM_ID, State.CONFIRM_MEASURE, State.CONFIRM_NOTE, State.MEASURE_USER ->
                end("I didn't hear an answer, so I did not save it.")
            State.MEASURING, State.PHOTO -> emptyList()   // waiting on the camera, not the operator
            else -> end(null)
        }
    }

    fun heard(said: String): List<Out> {
        if (!active) return emptyList()
        if (HeardParser.isQuiet(said)) return quietCommand()
        val h = HeardParser.parse(said)
        when (h) {
            is Heard.Operator -> { operator = h.name; return ask("Thank you, ${h.name}. $lastPrompt", remember = false) }
            Heard.Repeat -> return ask(lastPrompt)
            Heard.Done -> if (state !in setOf(State.NOTE_WAIT)) return end("Okay. I'm here if you need me.")
            else -> {}
        }
        return when (state) {
            State.OFFERED -> when (h) {
                Heard.Yes -> menuOrProject(null)
                Heard.No -> end("Okay.")
                is Heard.Choice -> menuOrProject(h.option)
                is Heard.Project -> confirmProject(h.id)
                is Heard.Dimensions -> if (project.isEmpty()) menuOrProject(Heard.Option.MEASURE) else userDims(h.mm)
                else -> notUnderstood(said)
            }
            State.ASK_PROJECT -> when (h) {
                is Heard.Project -> confirmProject(h.id)
                is Heard.Text -> projectFrom(h.text)?.let { confirmProject(it) } ?: ask("Please say the project number, for example 26, 436.")
                Heard.No -> end("Okay.")
                else -> ask("Please say the project number, for example 26, 436.")
            }
            State.CONFIRM_PROJECT -> when (h) {
                Heard.Yes -> { project = pendingProject; val next = afterProject; afterProject = null
                    if (next != null) choose(next, "Project ${ReadBack.project(project)}. ") else menu("Project ${ReadBack.project(project)}. ") }
                Heard.No -> { state = State.ASK_PROJECT; ask("Please say the project number again.") }
                is Heard.Project -> confirmProject(h.id)
                else -> ask("Is the project ${ReadBack.project(pendingProject)}? Please say yes or no.")
            }
            State.MENU -> when (h) {
                is Heard.Choice -> choose(h.option)
                is Heard.Dimensions -> userDims(h.mm)
                is Heard.Project -> confirmProject(h.id)
                Heard.No -> end("Okay.")
                Heard.Yes -> menu("")
                else -> notUnderstood(said)
            }
            State.ID_WAIT -> when (h) {
                is Heard.Project -> confirmProject(h.id)
                Heard.No -> end("Okay.")
                is Heard.Text, is Heard.Dimensions, Heard.Yes -> idFromVoice(said)
                is Heard.Choice -> if (h.option == Heard.Option.RECORD_ID) ask(lastPrompt) else listOf(Out.StopWatchingLabel) + choose(h.option)
                else -> idFromVoice(said)
            }
            State.CONFIRM_ID -> when (h) {
                Heard.Yes -> saveId()
                Heard.No -> { state = State.ID_WAIT; ask("Please say the sample ID, or show me the label again.") + Out.WatchLabel }
                else -> idFromVoice(said)   // they just said the right ID instead of "no"
            }
            State.MEASURING, State.PHOTO -> emptyList()
            State.CONFIRM_MEASURE -> when (h) {
                Heard.Yes -> saveMeasurement()
                Heard.No -> { state = State.MEASURE_USER; ask("Tell me the measurement, or say cancel.") }
                is Heard.Dimensions -> userDims(h.mm)
                is Heard.Choice -> if (h.option == Heard.Option.MEASURE) measureNow() else choose(h.option)
                else -> ask("Say yes to save, or tell me your measurement, for example 12 by 8 by 3.")
            }
            State.MEASURE_USER -> when (h) {
                is Heard.Dimensions -> userDims(h.mm)
                Heard.No -> menu("Not saved. ")
                is Heard.Choice -> if (h.option == Heard.Option.MEASURE) measureNow() else choose(h.option)
                else -> if (HeardParser.clean(said).let { it.contains("try again") || it.contains("measure again") }) measureNow()
                    else ask("Please say the measurement like 12 by 8 by 3, or say cancel.")
            }
            State.NOTE_WAIT -> when {
                h == Heard.Done || h == Heard.No -> menu("No note saved. ")
                said.isBlank() -> ask(lastPrompt)
                else -> { pendingNote = said.trim(); state = State.CONFIRM_NOTE; ask("I heard: $pendingNote. Save this note?") }
            }
            State.CONFIRM_NOTE -> when (h) {
                Heard.Yes -> saveNote()
                Heard.No -> { state = State.NOTE_WAIT; ask("Please say the note again.") }
                else -> ask("Say yes to save the note, or no to say it again.")
            }
            State.IDLE -> emptyList()
        }
    }

    fun labelRead(r: LabelRead): List<Out> {
        if (state != State.ID_WAIT) return emptyList()
        val m = r.match
        val id = when (m?.status) {
            MatchStatus.MATCHED, MatchStatus.FUZZY -> m.sampleId
            else -> return emptyList()   // keep watching; operator can always say it
        }
        val flags = buildList {
            if (m.status == MatchStatus.FUZZY) add("label read approximately: ${m.detail}")
        }
        return listOf(Out.StopWatchingLabel) + confirmId(id, r.source, flags, r.ref)
    }

    fun measured(m: Measured): List<Out> {
        if (state != State.MEASURING) return emptyList()
        pendingRef = m.ref
        val out = mutableListOf<Out>(Out.StopWorking)
        if (m.dims.isNullOrEmpty()) {
            pendingAi = emptyList()
            state = State.MEASURE_USER
            return out + ask("I couldn't measure: ${m.failure ?: "no tissue found"}. Tell me the measurement, or say try again.")
        }
        pendingAi = m.dims
        state = State.CONFIRM_MEASURE
        return out + ask("I measure ${ReadBack.dims(m.dims)}. Say yes to save, or tell me your measurement.")
    }

    fun photoTaken(ref: String?, failure: String? = null): List<Out> {
        if (state != State.PHOTO) return emptyList()
        if (ref == null) return listOf(Out.StopWorking) + menu("I couldn't take the photo: ${failure ?: "camera error"}. ")
        val r = Record(kind = Record.Kind.PHOTO, createdAt = clock(), project = project, sampleId = sampleId, operator = operator)
        return listOf(Out.StopWorking, Out.Save(r, ref)) + menu("Photo saved. ")
    }

    /**
     * The cloud model's reading of something the parser couldn't place, as JSON-ish fields:
     * intent (measure / record_id / note / photo / done / other), optional sample_id, dims.
     * null = model unavailable or timed out.
     */
    fun modelAnswer(intent: String?, sampleIdText: String? = null, dims: List<Double>? = null): List<Out> {
        if (!active) return emptyList()
        val out = mutableListOf<Out>(Out.StopWorking)
        return out + when (intent?.lowercase()) {
            "measure" -> if (!dims.isNullOrEmpty()) userDims(dims) else choose(Heard.Option.MEASURE)
            "record_id" -> if (!sampleIdText.isNullOrBlank()) idFromVoice(sampleIdText) else choose(Heard.Option.RECORD_ID)
            "note" -> choose(Heard.Option.NOTE)
            "photo" -> choose(Heard.Option.PHOTO)
            "done" -> end("Okay. I'm here if you need me.")
            "other" -> choose(Heard.Option.SOMETHING_ELSE)
            else -> fallbackNotUnderstood()
        }
    }

    // ---------------- steps ----------------

    private fun quietCommand(): List<Out> = when (quiet.onQuiet(clock())) {
        QuietRules.Result.MIC_CLOSED -> end(null, closeWith = "Mic off.")
        QuietRules.Result.QUIET_HOUR -> end(null, closeWith = "Okay, I'll be quiet for an hour.")
    }

    private fun menuOrProject(next: Heard.Option?): List<Out> {
        if (project.isEmpty()) { afterProject = next; state = State.ASK_PROJECT; return ask("Which project is this?") }
        return if (next != null) choose(next) else menu("")
    }

    private fun confirmProject(id: String): List<Out> {
        pendingProject = id
        state = State.CONFIRM_PROJECT
        return ask("Project ${ReadBack.project(id)}. Is that right?")
    }

    private fun projectFrom(text: String): String? =
        (Voice.parse(text) as? Voice.Command.Project)?.id
            ?: text.filter(Char::isDigit).takeIf { it.length == 5 }?.let { "${it.take(2)}-${it.drop(2)}" }

    private fun menu(prefix: String): List<Out> {
        state = State.MENU
        return ask(prefix + "I can measure, record the sample ID, take a photo, or take a note. What would you like?")
    }

    private fun choose(o: Heard.Option, prefix: String = ""): List<Out> = when (o) {
        Heard.Option.RECORD_ID -> { state = State.ID_WAIT; ask(prefix + "Show me the label, or say the sample ID.") + Out.WatchLabel }
        Heard.Option.MEASURE -> { if (prefix.isNotEmpty()) listOf(Out.Say(prefix.trim(), false)) + measureNow() else measureNow() }
        Heard.Option.NOTE -> { state = State.NOTE_WAIT; ask(prefix + "Go ahead with your note.") }
        Heard.Option.PHOTO -> { state = State.PHOTO; listOf(Out.Say(prefix + "Taking a photo. Please move your hands away.", false), Out.StartWorking, Out.Photo) }
        Heard.Option.SOMETHING_ELSE -> menu(prefix + "Sending by email, Chat or Asana isn't ready yet. ")
    }

    private fun measureNow(): List<Out> {
        state = State.MEASURING
        pendingUser = emptyList()
        return listOf(Out.Say("Measuring. Please move your hands away from the tissue.", false), Out.StartWorking, Out.Measure)
    }

    private fun userDims(mm: List<Double>): List<Out> {
        pendingUser = mm
        state = State.CONFIRM_MEASURE
        val mine = if (pendingAi.isNotEmpty()) " My measurement is ${ReadBack.dims(pendingAi)}." else ""
        return ask("I have your measurement, ${ReadBack.dims(mm)}.$mine Save?")
    }

    private fun idFromVoice(said: String): List<Out> {
        val spoken = when (val c = Voice.parse(said)) { is Voice.Command.Sample -> c.id; else -> normalizeSpoken(said) }
        if (spoken.count { it.isLetterOrDigit() } < 2) return ask("Please say the sample ID.")
        val m = matcher("dictated", spoken)
        val flags = mutableListOf<String>()
        val id = when (m?.status) {
            MatchStatus.MATCHED -> m.sampleId
            MatchStatus.FUZZY -> { flags += "dictated ID matched approximately"; m.sampleId }
            null -> { flags += "no sample list loaded"; spoken }
            else -> { flags += "not in sample list"; spoken }
        }
        return listOf(Out.StopWatchingLabel) + confirmId(id, "voice", flags, null)
    }

    private fun confirmId(id: String, source: String, flags: List<String>, ref: String?): List<Out> {
        pendingId = id; pendingIdSource = source; pendingIdFlags = flags; pendingRef = ref
        state = State.CONFIRM_ID
        val warn = if ("not in sample list" in flags) " This ID is not in the sample list." else ""
        return ask("I have sample ${ReadBack.sampleId(id)}.$warn Is that right?")
    }

    private fun saveId(): List<Out> {
        sampleId = pendingId
        val now = clock()
        val r = Record(kind = Record.Kind.SAMPLE_ID, createdAt = now, project = project, sampleId = pendingId,
            operator = operator, idSource = pendingIdSource, confirmedAt = now, flags = pendingIdFlags)
        return listOf(Out.Save(r, pendingRef)) + menu("Saved. ").let { anythingElse(it) }
    }

    private fun saveMeasurement(): List<Out> {
        val now = clock()
        val r = Record(kind = Record.Kind.MEASUREMENT, createdAt = now, project = project, sampleId = sampleId,
            operator = operator, confirmedAt = now, aiDims = pendingAi, userDims = pendingUser,
            flags = if (sampleId.isEmpty()) listOf("no sample ID recorded yet") else emptyList())
        val ref = pendingRef
        pendingAi = emptyList(); pendingUser = emptyList(); pendingRef = null
        return listOf(Out.Save(r, ref)) + anythingElse(menu("Measurement saved. "))
    }

    private fun saveNote(): List<Out> {
        val now = clock()
        val r = Record(kind = Record.Kind.NOTE, createdAt = now, project = project, sampleId = sampleId,
            operator = operator, confirmedAt = now, note = pendingNote)
        return listOf(Out.Save(r, null)) + anythingElse(menu("Note saved. "))
    }

    /** After a save, a short "Anything else?" instead of the whole menu again. */
    private fun anythingElse(menuOut: List<Out>): List<Out> = menuOut.map {
        if (it is Out.Say) Out.Say(it.text.substringBefore(" I can measure") + " Anything else?", true).also { s -> lastPrompt = s.text } else it
    }

    private fun notUnderstood(said: String): List<Out> {
        misunderstood++
        return listOf(Out.StartWorking, Out.AskModel(said, state.name))
    }

    private fun fallbackNotUnderstood(): List<Out> =
        if (misunderstood >= 3) end("Sorry, I'm having trouble understanding. I'll stop for now.")
        else ask("Sorry, I didn't catch that. You can say measure, sample ID, photo, or note.")

    private fun ask(text: String, remember: Boolean = true): List<Out> {
        if (remember) lastPrompt = text
        return listOf(Out.Say(text, true))
    }

    private fun end(say: String?, closeWith: String? = null): List<Out> {
        val out = mutableListOf<Out>(Out.CloseMic, Out.StopWatchingLabel, Out.StopWorking)
        (closeWith ?: say)?.let { out += Out.Say(it, false) }
        out += Out.Ended
        state = State.IDLE
        pendingAi = emptyList(); pendingUser = emptyList(); pendingRef = null; pendingNote = ""; pendingId = ""
        afterProject = null; misunderstood = 0
        return out
    }
}
