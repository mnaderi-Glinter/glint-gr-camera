package com.glintlab.grosscam

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.text.method.ScrollingMovementMethod
import android.view.KeyEvent
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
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
import com.glintlab.grosscam.core.GoogleRest
import com.glintlab.grosscam.core.MatchResult
import com.glintlab.grosscam.core.MatchStatus
import com.glintlab.grosscam.core.Row
import com.glintlab.grosscam.core.SampleEntry
import com.glintlab.grosscam.core.TableLayout
import com.glintlab.grosscam.core.matchSample
import com.glintlab.grosscam.core.normalize
import com.glintlab.grosscam.core.normalizeSpoken
import com.glintlab.grosscam.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * One screen: camera preview, project ID, status, last measurement.
 * A Bluetooth shutter / foot pedal (volume or Enter key presses) or the button takes a photo.
 * All reading and measuring happens on the phone; results go to Google Drive + Sheets.
 * If the sample ID can't be matched, the phone asks for it by voice.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var settings: Settings
    private lateinit var auth: GoogleAuth
    private lateinit var recorder: Recorder
    private lateinit var analyzer: Analyzer
    private var imageCapture: ImageCapture? = null
    private var camera: androidx.camera.core.Camera? = null
    private lateinit var tts: TextToSpeech
    private var busy = false
    private var lastTrigger = 0L

    /** Capture waiting for a spoken sample ID. */
    private class Waiting(val file: File, val project: String, val analysis: Analyzer.Result,
                          val entries: List<SampleEntry>, var attempts: Int = 0)
    private var waiting: Waiting? = null

    private val pendingDir by lazy { File(filesDir, "pending").apply { mkdirs() } }

    private val signInLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val err = auth.onSignInResult(r.resultCode, r.data)
        status(if (err == null) "Signed in to Google." else "Google sign-in was not completed: $err.\nTap Sign in and finish the Google screens (choose scientist@glintlab.com, then Allow).")
        if (err == null) loadStudy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.status.movementMethod = ScrollingMovementMethod()

        if (!OpenCVLoader.initLocal()) status("OpenCV failed to load.")
        settings = Settings(getSharedPreferences("grosscam", Context.MODE_PRIVATE))
        auth = GoogleAuth(this)
        recorder = Recorder(GoogleRest({ auth.accessToken() }), settings)
        analyzer = Analyzer(this)
        tts = TextToSpeech(this) { tts.language = Locale.US }

        b.project.setText(settings.project)
        b.capture.setOnClickListener { trigger() }
        b.settings.setOnClickListener { showSettings() }
        b.retry.setOnClickListener { sendPending() }
        b.signIn.setOnClickListener { signIn() }
        b.sayId.setOnClickListener { if (!busy) listen() }
        b.typeId.setOnClickListener { typeId() }
        b.skip.setOnClickListener { waiting?.let { heard(it, "skip") } }
        b.retake.setOnClickListener { waiting?.let { heard(it, "retake") } }

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera()
        else requestPermissions(needed, 1)
        updatePendingLabel()
        if (settings.testMode) status("Test mode: using typed sample IDs, nothing is uploaded. No sign-in needed.") else signIn()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) startCamera()
        else status("Camera permission is needed.")
    }

    override fun onDestroy() { tts.shutdown(); super.onDestroy() }

    // ---------- Google ----------

    private fun signIn() = auth.signIn(signInLauncher) { ok, err ->
        status(if (ok) "Signed in to Google." else "Google sign-in failed: $err")
        if (ok) loadStudy()
    }

    /** Read the project's sample list in the background so the first capture is quick. */
    private fun loadStudy(refresh: Boolean = false) {
        val project = settings.project
        if (!PROJECT.matches(project)) return
        if (settings.testMode) { status("Test mode: using typed sample IDs, nothing is uploaded."); return }
        lifecycleScope.launch {
            val s = withContext(Dispatchers.IO) { runCatching { recorder.study(project, refresh) } }
            s.onSuccess {
                status("Project $project: ${it.entries.size} sample IDs from " +
                    (if (it.listFiles.isEmpty()) "no sample list found." else it.listFiles.joinToString()))
            }.onFailure { status("Could not open project $project in Drive: ${it.message}") }
        }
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
        when {
            busy -> return
            waiting != null -> listen()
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
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture).also {
                it.cameraControl.setZoomRatio(settings.zoom)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun capture() {
        val project = b.project.text.toString().trim()
        if (!PROJECT.matches(project)) {
            speak("Please enter the project I D first.")
            status("Enter a project ID like 26-436.")
            return
        }
        if (project != settings.project) { settings.project = project; loadStudy() }
        val ic = imageCapture ?: return
        busy = true
        status("Focusing…")
        val point = b.preview.meteringPointFactory.createPoint(b.preview.width / 2f, b.preview.height / 2f)
        val action = FocusMeteringAction.Builder(point).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        val focus = camera?.cameraControl?.startFocusAndMetering(action)
        val shoot = Runnable {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(pendingDir, "${project}_$stamp.jpg")
            ic.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(r: ImageCapture.OutputFileResults) { analyse(file, project) }
                    override fun onError(e: ImageCaptureException) {
                        busy = false; status("Camera error: ${e.message}"); speak("Camera error.")
                    }
                })
        }
        if (focus != null) focus.addListener(shoot, ContextCompat.getMainExecutor(this)) else shoot.run()
    }

    // ---------- On-phone analysis ----------

    private fun analyse(file: File, project: String) {
        status("Reading labels and measuring…")
        updatePendingLabel()
        lifecycleScope.launch {
            val (entries, listLine) = withContext(Dispatchers.IO) { loadEntries(project) }
            val a = withContext(Dispatchers.Default) { runCatching { analyzer.analyze(file, settings.layout(), entries) { lines -> status((listOf(listLine) + lines).joinToString("\n")) } } }
            a.onFailure { busy = false; status("Analysis failed: ${it.message}\nPhoto kept on phone."); speak("Analysis failed."); return@launch }
            val analysis = a.getOrThrow().let { it.copy(report = listOf(listLine) + it.report) }
            (analysis.annotatedJpeg ?: analysis.previewJpeg)?.let { b.lastImage.setImageBitmap(BitmapFactory.decodeByteArray(it, 0, it.size)) }
            lastReport = analysis.report + matchLine(matchSample(analysis.reads(), entries), entries)
            val m = decide(analysis, entries, null)
            if (m != null) save(file, project, analysis, m, null)
            else {
                waiting = Waiting(file, project, analysis, entries)
                busy = false
                val reason = failureReason(analysis, entries)
                status(lastReport.joinToString("\n") + "\n\n$reason\nSay the ID, type it, save without an ID, or retake.")
                showAnswerBar(true)
                speak("$reason Say the sample I D, or say skip, or retake.") { runOnUiThread { listen() } }
            }
        }
    }

    private var lastReport: List<String> = emptyList()

    /** One plain sentence on why no ID was matched, for the screen and the voice prompt. */
    private fun failureReason(a: Analyzer.Result, entries: List<SampleEntry>): String {
        val seen = a.objectsSeen.ifBlank { null }
        val text = a.zoneText.values.joinToString(" ").trim()
        return when {
            entries.isEmpty() && !settings.testMode -> "I can't find a sample list for project ${settings.project}."
            entries.isEmpty() -> "There are no test sample I Ds typed in Settings."
            a.annotatedJpeg == null -> "I can't see all four table markers."
            seen == null -> "I don't see anything between the markers."
            text.isBlank() && a.barcodes.isEmpty() -> "I see $seen, but I can't read any label."
            else -> "I see $seen and read ${text.take(40)}, but it isn't in the sample list."
        }
    }

    private fun showAnswerBar(show: Boolean) = runOnUiThread {
        b.answerBar.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun typeId() {
        val w = waiting ?: return
        val input = EditText(this).apply { hint = "Sample ID"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS }
        AlertDialog.Builder(this).setTitle("Type the sample ID").setView(input)
            .setPositiveButton("OK") { _, _ ->
                val typed = input.text.toString().trim()
                if (typed.isEmpty()) return@setPositiveButton
                val m = decide(w.analysis, w.entries, typed)
                    ?: MatchResult(MatchStatus.UNMATCHED, typed, "typed", detail = "typed ID not in sample list")
                save(w.file, w.project, w.analysis, m, typed)
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Sample IDs: typed test IDs in test mode, otherwise the project's sample lists in Drive. Plus a report line. */
    private fun loadEntries(project: String): Pair<List<SampleEntry>, String> {
        if (settings.testMode) {
            val ids = settings.testIds.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { SampleEntry(it) }
            return ids to "${if (ids.isEmpty()) "✗" else "✓"} Test mode: ${ids.size} typed sample IDs (nothing uploaded)"
        }
        return runCatching { recorder.study(project) }.fold(
            { s -> s.entries to (if (s.entries.isEmpty()) "✗ Sample list: no IDs found for $project" +
                    (if (s.listFiles.isEmpty()) " (no list file named $project)" else " in ${s.listFiles.joinToString()}")
                else "✓ Sample list: ${s.entries.size} IDs from ${s.listFiles.joinToString()}") },
            { e -> emptyList<SampleEntry>() to "✗ Sample list not loaded: ${e.message}" },
        )
    }

    private fun matchLine(m: MatchResult, entries: List<SampleEntry>): String = when {
        entries.isEmpty() -> "✗ Match: no sample IDs to match against"
        m.status == MatchStatus.MATCHED || m.status == MatchStatus.FUZZY -> "✓ Match: ${m.sampleId} (${m.status.name.lowercase()}, from ${m.source})"
        m.status == MatchStatus.UNMATCHED -> "✗ Match: text read doesn't match any of the ${entries.size} IDs"
        else -> "✗ Match: ${m.status.name.lowercase()}: ${m.detail} ${m.alternatives.joinToString()}"
    }

    /** A result good enough to save without asking, or null to ask by voice. */
    private fun decide(a: Analyzer.Result, entries: List<SampleEntry>, dictated: String?): MatchResult? {
        val m = matchSample(a.reads(dictated), entries)
        if (m.status == MatchStatus.MATCHED || m.status == MatchStatus.FUZZY) return m
        if (entries.isEmpty()) {
            // No list to check against: take a dictated ID, a barcode, or a label line that starts with the project ID.
            val project = settings.project
            val guess = dictated?.takeIf { it.isNotBlank() }?.let { it to "dictated" }
                ?: a.barcodes.firstOrNull()?.let { it to "barcode" }
                ?: listOf("slide", "cassette", "container").firstNotNullOfOrNull { src ->
                    a.zoneText[src]?.lines()?.map(::normalize)?.firstOrNull { it.startsWith(project) }?.let { it to src }
                }
            return guess?.let { MatchResult(MatchStatus.UNMATCHED, it.first, it.second, 0.0, detail = "not checked against a sample list") }
        }
        return null
    }

    private fun describe(a: Analyzer.Result): String = buildString {
        a.zoneText.forEach { (k, v) -> if (v.isNotBlank()) append("$k: ${v.replace('\n', ' ')}\n") }
        if (a.objectsSeen.isNotBlank()) append("seen: ${a.objectsSeen}\n")
        if (a.barcodes.isNotEmpty()) append("barcode: ${a.barcodes.joinToString()}\n")
        val pieces = a.tissue?.pieces.orEmpty()
        pieces.maxByOrNull { it.areaMm2 }?.let {
            append("tissue: %.1f × %.1f mm (%d piece%s)\n".format(it.lengthMm, it.widthMm, pieces.size, if (pieces.size == 1) "" else "s"))
        }
        if (a.flags.isNotEmpty()) append("flags: ${a.flags.joinToString("; ")}")
    }.trim()

    private fun save(file: File, project: String, a: Analyzer.Result, m: MatchResult, dictated: String?) {
        busy = true
        waiting = null
        showAnswerBar(false)
        status(describe(a) + "\n\nSaving to Drive…")
        val stamp = file.nameWithoutExtension.substringAfter('_')
        val when_ = runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(stamp)!!) }.getOrDefault(stamp)
        val capture = Row.Capture(
            captureNumber = 0,
            cassetteText = a.zoneText["cassette"].orEmpty().replace('\n', ' '),
            slideText = a.zoneText["slide"].orEmpty().replace('\n', ' '),
            containerText = a.zoneText["container"].orEmpty().replace('\n', ' '),
            barcode = a.barcodes.joinToString("; "),
            dictated = dictated.orEmpty(),
            match = m, tissue = a.tissue, objectsSeen = a.objectsSeen, dateTime = when_, project = project, operator = settings.operator,
            extraFlags = a.flags.filter { it !in a.tissue?.flags.orEmpty() } + listOfNotNull(m.detail.ifBlank { null }),
        )
        if (settings.testMode) {
            busy = false
            file.delete(); sidecar(file).delete(); updatePendingLabel()
            status((lastReport + "Result: ${m.sampleId.ifBlank { "no ID" }} [${m.status}]").joinToString("\n") + "\n\nTest mode: nothing uploaded.")
            speak("Test. ${spell(m.sampleId.ifBlank { "no I D" })}.")
            return
        }
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { recorder.record(project, file.readBytes(), a, capture) } }
            busy = false
            r.onSuccess { n ->
                file.delete(); sidecar(file).delete()
                val piece = a.tissue?.pieces?.maxByOrNull { it.areaMm2 }
                val size = piece?.let { ". Tissue %.0f by %.0f millimetres".format(it.lengthMm, it.widthMm) }.orEmpty()
                val id = m.sampleId.ifBlank { "no I D" }
                status("Saved #$n  $id  [${m.status}]\n\n" + lastReport.joinToString("\n") + "\n\n" + describe(a))
                speak("Saved number $n. ${spell(id)}$size.")
            }.onFailure { e ->
                if (dictated != null) sidecar(file).writeText(dictated)
                status("Not uploaded, photo kept on phone (${e.message}). Use Send pending.")
                speak("Upload failed. The photo is saved on the phone.")
            }
            updatePendingLabel()
        }
    }

    private fun sidecar(f: File) = File(f.path.removeSuffix(".jpg") + ".dictated.txt")

    /** Re-run photos that failed to upload (no voice questions; unmatched ones are saved as unmatched). */
    private fun sendPending() {
        if (busy) return
        val f = pendingDir.listFiles { x -> x.name.endsWith(".jpg") }?.minByOrNull { it.name } ?: return
        if (waiting?.file == f) return
        busy = true
        val project = f.name.substringBefore('_')
        val dictated = sidecar(f).takeIf { it.exists() }?.readText()
        status("Re-processing ${f.name}…")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val entries = recorder.study(project).entries
                    val a = analyzer.analyze(f, settings.layout(), entries)
                    a to (decide(a, entries, dictated) ?: MatchResult(MatchStatus.UNMATCHED, detail = "re-sent without an ID"))
                }
            }
            busy = false
            r.onSuccess { (a, m) -> save(f, project, a, m, dictated) }
                .onFailure { status("Still can't send: ${it.message}") }
        }
    }

    private fun updatePendingLabel() {
        val n = pendingDir.listFiles { x -> x.name.endsWith(".jpg") }?.size ?: 0
        b.retry.text = if (n == 0) "Send pending" else "Send pending ($n)"
    }

    // ---------- Voice ----------

    private fun spell(id: String) = id.replace("-", " dash ").replace("_", " ")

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

    private fun listen() {
        val w = waiting ?: return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status("Speech recognition not available on this phone."); return }
        busy = true
        status("Listening… say the sample ID, \"skip\", or \"retake\".")
        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                val said = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                rec.destroy(); busy = false
                heard(w, said)
            }
            override fun onError(error: Int) {
                rec.destroy(); busy = false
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
        rec.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true))
    }

    private fun heard(w: Waiting, said: String) {
        val word = said.trim().lowercase()
        when {
            word in setOf("retake", "again", "cancel", "delete", "discard") -> {
                waiting = null; showAnswerBar(false); w.file.delete(); updatePendingLabel()
                status("Discarded. Ready."); speak("Discarded. Ready for the next photo.")
            }
            word in setOf("skip", "save", "no id", "no i d", "unknown") ->
                save(w.file, w.project, w.analysis, MatchResult(MatchStatus.UNMATCHED, detail = "saved without an ID"), null)
            else -> {
                val d = normalizeSpoken(said)
                w.attempts++
                val m = decide(w.analysis, w.entries, d)
                when {
                    m != null -> save(w.file, w.project, w.analysis, m, d)
                    w.attempts >= 2 -> save(w.file, w.project, w.analysis,
                        MatchResult(MatchStatus.UNMATCHED, d, "dictated", detail = "dictated ID not in sample list"), d)
                    else -> {
                        status("Heard \"$d\": not in the sample list. Press the button to try again.")
                        speak("I heard ${spell(d)}. That is not in the sample list. Say it again, or say skip.") { runOnUiThread { listen() } }
                    }
                }
            }
        }
    }

    // ---------- Settings ----------

    private fun showSettings() {
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 18, 0, 0) }
        fun field(value: String, multi: Boolean = false) = EditText(this).apply {
            setText(value)
            if (multi) { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; maxLines = 8 }
        }
        val op = field(settings.operator)
        val zoom = field(settings.zoom.toString())
        val root = field(settings.rootFolderId)
        val lists = field(settings.listsFolderId)
        val tab = field(settings.grossingTab)
        val layout = field(settings.layoutJson, multi = true)
        val test = android.widget.CheckBox(this).apply { text = "Test mode: use the IDs below, upload nothing"; isChecked = settings.testMode }
        val testIds = field(settings.testIds, multi = true).apply { hint = "One sample ID per line" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 12, 48, 0)
            listOf("Operator initials" to op, "Camera zoom (3 = about 50 × 37 cm at 1 m)" to zoom,
                "Images folder ID (Grossing-Accessioning Images)" to root, "Sample lists folder ID" to lists,
"Grossing tab name" to tab, "Marker layout (mm)" to layout,
            ).forEach { (t, v) -> addView(label(t)); addView(v) }
            addView(label("Testing")); addView(test); addView(testIds)
        }
        AlertDialog.Builder(this).setTitle("Settings").setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                settings.operator = op.text.toString().trim()
                settings.testMode = test.isChecked
                settings.testIds = testIds.text.toString()
                zoom.text.toString().toFloatOrNull()?.let { settings.zoom = it; camera?.cameraControl?.setZoomRatio(it) }
                settings.rootFolderId = root.text.toString().trim()
                settings.listsFolderId = lists.text.toString().trim()
                settings.grossingTab = tab.text.toString().trim()
                runCatching { TableLayout.fromJson(layout.text.toString()) }
                    .onSuccess { settings.layoutJson = it.toJson() }
                    .onFailure { status("Layout not saved: ${it.message}") }
                loadStudy(refresh = true)
            }
            .setNeutralButton("Reload sample list") { _, _ -> loadStudy(refresh = true) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun status(text: String) = runOnUiThread { b.status.text = text }

    companion object { private val PROJECT = Regex("""^\d{2}-\d{3}$""") }
}
