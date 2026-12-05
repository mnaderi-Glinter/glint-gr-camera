package com.glintlab.grosscam

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.glintlab.grosscam.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * One screen: camera preview, project ID, status. A Bluetooth shutter / foot pedal
 * (they send volume or Enter key presses) or the on-screen button takes a photo.
 * The service's reply is spoken; if the sample ID is unsure the app listens for an answer.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var imageCapture: ImageCapture? = null
    private var camera: androidx.camera.core.Camera? = null
    private lateinit var tts: TextToSpeech
    private var busy = false
    private var pendingAnswerFor: String? = null
    private var lastTrigger = 0L

    private val prefs by lazy { getSharedPreferences("grosscam", Context.MODE_PRIVATE) }
    private val pendingDir by lazy { File(filesDir, "pending").apply { mkdirs() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.project.setText(prefs.getString("project", ""))
        b.capture.setOnClickListener { trigger() }
        b.settings.setOnClickListener { showSettings() }
        b.retry.setOnClickListener { sendPending() }

        tts = TextToSpeech(this) { tts.language = Locale.US }

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            startCamera()
        } else {
            requestPermissions(needed, 1)
        }
        updatePendingLabel()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) startCamera()
        else status("Camera permission is needed.")
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }

    // ---------- Hardware button ----------

    private val triggerKeys = setOf(
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK,
    )

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in triggerKeys && !b.project.hasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) trigger()
            return true  // swallow, so volume doesn't change
        }
        return super.dispatchKeyEvent(event)
    }

    private fun trigger() {
        val now = System.currentTimeMillis()
        if (now - lastTrigger < 1500) return  // some remotes send two key codes per press
        lastTrigger = now
        val waiting = pendingAnswerFor
        when {
            busy -> return
            waiting != null -> listenForAnswer(waiting)
            else -> capture()
        }
    }

    // ---------- Camera ----------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = b.preview.surfaceProvider }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(95)
                .build()
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun capture() {
        val project = b.project.text.toString().trim()
        if (!Regex("""^\d{2}-\d{3}$""").matches(project)) {
            speak("Please enter the project I D first.")
            status("Enter a project ID like 26-436.")
            return
        }
        prefs.edit().putString("project", project).apply()
        val ic = imageCapture ?: return
        busy = true
        status("Focusing…")

        // Focus on the centre of the table before each shot.
        val point = b.preview.meteringPointFactory.createPoint(b.preview.width / 2f, b.preview.height / 2f)
        val action = FocusMeteringAction.Builder(point).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        val focus = camera?.cameraControl?.startFocusAndMetering(action)
        val shoot = Runnable {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(pendingDir, "${project}_$stamp.jpg")
            ic.takePicture(
                ImageCapture.OutputFileOptions.Builder(file).build(),
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                        status("Analysing…")
                        upload(file, project)
                    }

                    override fun onError(e: ImageCaptureException) {
                        busy = false
                        status("Camera error: ${e.message}")
                        speak("Camera error.")
                    }
                })
        }
        if (focus != null) focus.addListener(shoot, ContextCompat.getMainExecutor(this)) else shoot.run()
    }

    // ---------- Service calls ----------

    private fun api(): Api? {
        val url = prefs.getString("url", "").orEmpty()
        if (url.isBlank()) {
            status("Set the server address in Settings.")
            return null
        }
        return Api(url, prefs.getString("key", "").orEmpty())
    }

    private fun upload(file: File, project: String) {
        val api = api() ?: run { busy = false; updatePendingLabel(); return }
        lifecycleScope.launch {
            val reply = withContext(Dispatchers.IO) {
                runCatching { api.sendCapture(file, project, prefs.getString("operator", "").orEmpty()) }
            }
            busy = false
            reply.onSuccess { r ->
                file.delete()
                handleReply(r)
            }.onFailure { e ->
                status("Upload failed, photo kept on phone.\n${e.message}")
                speak("Upload failed. The photo is saved on the phone.")
            }
            updatePendingLabel()
        }
    }

    private fun handleReply(r: CaptureReply) {
        status("#${r.captureNumber}  ${r.sampleId.ifBlank { "no ID" }}  [${r.status}]\n\n${r.say}")
        pendingAnswerFor = if (r.needsAnswer) r.captureId else null
        speak(r.say) { if (r.needsAnswer) runOnUiThread { listenForAnswer(r.captureId) } }
    }

    private fun sendPending() {
        val files = pendingDir.listFiles()?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty() || busy) return
        val f = files.first()
        busy = true
        status("Sending ${f.name}…")
        upload(f, f.name.substringBefore('_'))
    }

    private fun updatePendingLabel() {
        val n = pendingDir.listFiles()?.size ?: 0
        b.retry.text = if (n == 0) "Send pending" else "Send pending ($n)"
    }

    // ---------- Voice ----------

    private fun speak(text: String, done: (() -> Unit)? = null) {
        val id = System.nanoTime().toString()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == id) done?.invoke() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { if (utteranceId == id) done?.invoke() }
        })
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun listenForAnswer(captureId: String) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            status("Speech recognition not available on this phone.")
            return
        }
        busy = true
        status("Listening… say the sample ID, \"yes\", or \"skip\".")
        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                val said = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                rec.destroy()
                sendAnswer(captureId, said)
            }

            override fun onError(error: Int) {
                rec.destroy()
                busy = false
                status("Didn't catch that. Press the button to answer again.")
                speak("Sorry, I didn't catch that. Press the button and try again.")
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        rec.startListening(intent)
    }

    private fun sendAnswer(captureId: String, said: String) {
        val api = api() ?: run { busy = false; return }
        status("Heard: \"$said\"")
        lifecycleScope.launch {
            val reply = withContext(Dispatchers.IO) { runCatching { api.sendAnswer(captureId, said) } }
            busy = false
            reply.onSuccess { handleReply(it) }
                .onFailure { status("Could not send answer: ${it.message}") }
        }
    }

    // ---------- Settings ----------

    private fun showSettings() {
        fun field(hint: String, key: String) = EditText(this).apply {
            this.hint = hint
            setText(prefs.getString(key, ""))
        }
        val url = field("Server address (https://…)", "url")
        val key = field("API key", "key")
        val op = field("Operator initials (optional)", "operator")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(url); addView(key); addView(op)
        }
        AlertDialog.Builder(this).setTitle("Settings").setView(box)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit()
                    .putString("url", url.text.toString().trim())
                    .putString("key", key.text.toString().trim())
                    .putString("operator", op.text.toString().trim())
                    .apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun status(text: String) = runOnUiThread { b.status.text = text }
}
