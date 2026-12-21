package com.glintlab.grossassist

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Speaking and listening. The mic only opens after a question, stays open for the listening window
 * (re-arming the recogniser after each silence), and is never open while the phone is speaking or working.
 * All methods: main thread.
 */
class VoiceIO(
    private val context: Context,
    private val onHeard: (String) -> Unit,
    private val onWindowClosed: () -> Unit,
    private val onMicState: (Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val queue = ArrayDeque<Pair<String, Boolean>>()
    private var speaking = false
    private var recognizer: SpeechRecognizer? = null
    private var deadline = 0L
    private var listening = false
    var muted = false
        set(v) { field = v; if (v) stopRecognizer() }

    fun start() {
        tts = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            tts?.language = Locale.US
            tts?.setSpeechRate(0.9f)
            main.post { next() }
        }.apply {
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { main.post { speaking = false; afterSpeech(id); next() } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { main.post { speaking = false; afterSpeech(id); next() } }
            })
        }
    }

    /** Queue a sentence; when [listen], the mic opens for [windowMs] after it has been spoken. */
    fun say(text: String, listen: Boolean, windowMs: Long) {
        pendingWindow = windowMs
        if (listening) { listening = false; onMicState(false) }
        stopRecognizer()
        queue.addLast(text to listen)
        next()
    }

    private var pendingWindow = 45_000L
    private var listenAfter = HashSet<String>()

    private fun next() {
        if (speaking || !ttsReady || queue.isEmpty()) return
        val (text, listen) = queue.removeFirst()
        speaking = true
        val id = "u${System.nanoTime()}"
        if (listen) listenAfter += id
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, id)
    }

    private fun afterSpeech(id: String?) {
        if (id != null && listenAfter.remove(id) && queue.isEmpty()) openMic(pendingWindow)
        else if (listening && queue.isEmpty()) arm()   // mic was opened while speaking: start now
    }

    fun openMic(windowMs: Long) {
        deadline = System.currentTimeMillis() + windowMs
        listening = true
        onMicState(true)
        arm()
    }

    /** Close at once ("turn the mic off"). */
    fun closeMic() {
        listening = false
        deadline = 0
        stopRecognizer()
        onMicState(false)
    }

    private fun arm() {
        if (!listening || muted || speaking) return
        if (System.currentTimeMillis() >= deadline) { closeMic(); onWindowClosed(); return }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) { closeMic(); return }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also { recognizer = it }
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                val said = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (said.isBlank()) { main.postDelayed({ arm() }, 150); return }
                // One answer per question: the dialogue asks again (and re-opens the mic) when it needs more.
                listening = false
                onMicState(false)
                onHeard(said)
            }
            override fun onError(error: Int) { main.postDelayed({ arm() }, if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 500 else 150) }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        rec.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            // On-phone speech recognition; no audio is stored.
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true))
    }

    /** Re-open after being muted (e.g. working sound finished) if the window is still running. */
    fun resume() { if (listening) arm() }

    private fun stopRecognizer() { runCatching { recognizer?.cancel() } }

    fun shutdown() {
        closeMic()
        recognizer?.destroy(); recognizer = null
        tts?.shutdown(); tts = null
    }
}

/** Soft "click-click" while the app is thinking (mic muted meanwhile). */
class Clicker {
    private val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 25)
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 30)
            main.postDelayed({ if (running) tone.startTone(ToneGenerator.TONE_PROP_BEEP, 30) }, 160)
            main.postDelayed(this, 1200)
        }
    }

    fun start() { if (!running) { running = true; main.post(tick) } }
    fun stop() { running = false; main.removeCallbacks(tick) }
    fun release() { stop(); tone.release() }
}
