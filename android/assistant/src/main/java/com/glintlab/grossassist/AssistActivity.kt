package com.glintlab.grossassist

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.glintlab.grosscam.core.GoogleRest
import com.glintlab.grosscam.core.MatchResult
import com.glintlab.grosscam.core.MatchStatus
import com.glintlab.grosscam.core.SampleEntry
import com.glintlab.grosscam.core.assist.Card
import com.glintlab.grosscam.core.assist.CloudModel
import com.glintlab.grosscam.core.assist.Dialogue
import com.glintlab.grosscam.core.assist.Dialogue.Out
import com.glintlab.grosscam.core.assist.Motion
import com.glintlab.grosscam.core.assist.AssistRow
import com.glintlab.grosscam.core.assist.OfflineQueue
import com.glintlab.grosscam.core.assist.QcOverlay
import com.glintlab.grosscam.core.assist.QuietRules
import com.glintlab.grosscam.core.assist.Record
import com.glintlab.grosscam.core.assist.Trigger
import com.glintlab.grosscam.core.matchSample
import com.glintlab.grosscam.core.normalize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * The station screen. The phone watches the table; a green "Assist" card plus activity makes it
 * offer help by voice; everything else is spoken. Buttons here are for setup and testing only.
 */
class AssistActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var tokens: TokenStore
    private lateinit var queue: OfflineQueue
    private lateinit var voice: VoiceIO
    private lateinit var clicker: Clicker
    private lateinit var auth: GoogleAuth
    private lateinit var sync: Sync
    private val vision by lazy { Vision() }
    private val quiet = QuietRules()
    private val trigger = Trigger()
    private lateinit var dialogue: Dialogue
    @Volatile private var entries: List<SampleEntry> = emptyList()

    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var cardChip: TextView
    private lateinit var micChip: TextView
    private lateinit var syncChip: TextView
    private lateinit var heardLine: TextView
    private lateinit var thumb: ImageView

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private val analysisExec = Executors.newSingleThreadExecutor()
    private var lastSmall: ByteArray? = null
    private val diag = Diagnostics()
    private lateinit var events: EventLog
    private lateinit var diagText: TextView
    private lateinit var reportPanel: LinearLayout
    private lateinit var reportText: TextView
    private var showDiag = false
    private var selfTesting = false
    private var selfTestHeard: kotlinx.coroutines.CompletableDeferred<String?>? = null
    private var lastReport = ""
    /** Testing without a printed card: null = use the camera. */
    private var cardOverride: Card? = null

    private var working = false
    private var busyCapture = false
    private var watchJob: Job? = null
    private val refs = LinkedHashMap<String, Any>()
    private var refN = 0

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) startCamera() else status("Camera and microphone permission are needed.")
    }
    private val signInLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val why = auth.onSignInResult(r.resultCode, r.data)
        status(if (why == null) "Signed in to Google." else "Sign-in didn't finish: $why")
        if (why == null) { reloadEntries(); syncNow() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!OpenCVLoader.initLocal()) android.util.Log.e("assist", "OpenCV failed to load")
        prefs = Prefs(this)
        events = EventLog(filesDir)
        events.add("app started")
        tokens = TokenStore(this)
        queue = OfflineQueue(File(filesDir, "queue"))
        auth = GoogleAuth(this)
        sync = Sync(GoogleRest(auth::accessToken), prefs, queue, filesDir)
        clicker = Clicker()
        dialogue = Dialogue(matcher = { src, text ->
            val e = entries
            if (e.isEmpty()) null else matchSample(mapOf(src to listOf(text)), e)
        }, quiet = quiet)
        dialogue.project = prefs.project
        dialogue.operator = prefs.operator
        voice = VoiceIO(this,
            onHeard = { said ->
                heardLine.text = "Heard: \"$said\""
                events.add("heard: $said")
                val st = selfTestHeard
                if (st != null) { selfTestHeard = null; st.complete(said) } else act(dialogue.heard(said))
            },
            onWindowClosed = {
                val st = selfTestHeard
                if (st != null) { selfTestHeard = null; st.complete(null) } else { events.add("mic window closed"); act(dialogue.micTimeout()) }
            },
            onMicState = { on -> micChip.text = if (on) "● Mic on" else "Mic off"; micChip.setTextColor(if (on) Color.rgb(255, 80, 80) else Color.GRAY) })
        voice.start()
        buildUi()
        entries = sync.cachedEntries(prefs.project)
        refreshSyncChip()
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (need.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera() else permissions.launch(need)
        reloadEntries()
        lifecycleScope.launch { while (isActive) { syncNow(); delay(60_000) } }
        status("Ready. Show the green Assist card to start.")
    }

    override fun onResume() {
        super.onResume()
        // Settings may have changed.
        if (!dialogue.active) {
            if (dialogue.project != prefs.project) { dialogue.project = prefs.project; reloadEntries() }
            dialogue.operator = prefs.operator
        }
        camera?.cameraControl?.setZoomRatio(prefs.zoom)
    }

    override fun onDestroy() {
        voice.shutdown(); clicker.release(); analysisExec.shutdown()
        super.onDestroy()
    }

    // ---------------- UI ----------------

    private fun buildUi() {
        preview = PreviewView(this)
        status = TextView(this).apply { textSize = 26f; setTextColor(Color.WHITE); setShadowLayer(6f, 0f, 0f, Color.BLACK) }
        heardLine = TextView(this).apply { textSize = 16f; setTextColor(Color.LTGRAY) }
        cardChip = chip("Card: none")
        micChip = chip("Mic off")
        syncChip = chip("").apply { setTextColor(Color.rgb(255, 160, 0)) }
        diagText = TextView(this).apply {
            textSize = 14f; setTextColor(Color.rgb(170, 255, 170)); typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundColor(Color.argb(150, 0, 0, 0)); setPadding(12, 8, 12, 8); visibility = android.view.View.GONE
        }
        thumb = ImageView(this).apply { adjustViewBounds = true; maxHeight = 360 }
        val chips = LinearLayout(this).apply { addView(cardChip); addView(micChip); addView(syncChip) }
        val buttons = LinearLayout(this).apply {
            addView(Button(context).apply { text = "Settings"; setOnClickListener { startActivity(Intent(context, SettingsActivity::class.java)) } })
            addView(Button(context).apply { text = "Sign in"; setOnClickListener { auth.signIn(signInLauncher) { ok, why -> status(if (ok) "Signed in." else "Sign-in failed: $why") } } })
            addView(Button(context).apply { text = "Test card: camera"; setOnClickListener {
                cardOverride = when (cardOverride) { null -> Card.ASSIST; Card.ASSIST -> Card.OFF; else -> null }
                text = "Test card: " + (cardOverride?.name?.lowercase() ?: "camera")
            } })
            addView(Button(context).apply { text = "Talk"; setOnClickListener { offer() } })
            addView(Button(context).apply { text = "Diagnostics"; setOnClickListener { showDiag = !showDiag; diagText.visibility = if (showDiag) android.view.View.VISIBLE else android.view.View.GONE } })
            addView(Button(context).apply { text = "Self-test"; setOnClickListener { selfTest() } })
            addView(Button(context).apply { text = "Share log"; setOnClickListener { share(lastReport) } })
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 16)
            addView(chips); addView(status); addView(heardLine); addView(diagText); addView(thumb)
        }
        reportText = TextView(this).apply { textSize = 15f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.MONOSPACE }
        reportPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.argb(235, 20, 20, 20)); setPadding(32, 24, 32, 24)
            visibility = android.view.View.GONE
            val bar = LinearLayout(context)
            bar.addView(Button(context).apply { text = "Close"; setOnClickListener { reportPanel.visibility = android.view.View.GONE } })
            bar.addView(Button(context).apply { text = "Share report"; setOnClickListener { share(lastReport) } })
            addView(bar)
            addView(android.widget.ScrollView(context).apply { addView(reportText) }, LinearLayout.LayoutParams(-1, -1))
        }
        val root = FrameLayout(this)
        root.addView(preview, ViewGroup.LayoutParams(-1, -1))
        root.addView(col, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(android.widget.HorizontalScrollView(this).apply { addView(buttons) }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))
        root.addView(reportPanel, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
    }

    private fun chip(s: String) = TextView(this).apply { text = s; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, 0, 32, 0) }
    private fun status(s: String) { status.text = s }

    private fun refreshSyncChip() {
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { queue.pendingCount() }
            syncChip.text = if (n == 0) "" else "⚠ Not synced: $n"
        }
    }

    // ---------------- camera ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val p = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            imageCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(android.util.Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(analysisExec, ::onFrame)
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, p, imageCapture, analysis).also {
                it.cameraControl.setZoomRatio(prefs.zoom)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** ~3 frames a second: movement on the table and which card side is showing. */
    private fun onFrame(img: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            val plane = img.planes[0]
            val buf = plane.buffer
            val y = ByteArray(buf.remaining()).also { buf.get(it) }
            val small = Motion.downsample(y, img.width, img.height, plane.rowStride)
            val motion = lastSmall?.let { Motion.score(it, small) } ?: 0.0
            lastSmall = small
            val reading = runCatching { vision.card(y, img.width, img.height, plane.rowStride) }
                .getOrElse { Vision.CardReading(Card.NONE, emptyList(), 0.0, img.width, 0) }
            diag.add(now, reading, motion)
            val seen = cardOverride ?: reading.card
            runOnUiThread { onTrigger(now, seen, motion) }
            Thread.sleep(150)
        } finally {
            img.close()
        }
    }

    private fun onTrigger(now: Long, seen: Card, motion: Double) {
        // While the app is busy (speaking, working, taking a still) its own activity shouldn't count.
        val events = trigger.onFrame(now, seen, if (working || busyCapture) 0.0 else motion, quiet)
        for (e in events) when (e) {
            Trigger.Event.Offer -> if (!selfTesting) { events.add("offer (card + activity)"); offer() }
            Trigger.Event.ForgottenCard -> if (!selfTesting) { events.add("forgotten card reminder"); act(dialogue.forgottenCard()) }
            Trigger.Event.Withdrawn -> act(dialogue.withdrawn())
            is Trigger.Event.CardChanged -> {
                events.add("card -> ${e.card.name.lowercase()} (marker ${diag.cardSidePx(now).toInt()} px)")
                cardChip.text = "Card: " + when (e.card) { Card.ASSIST -> "Assist ✓"; Card.OFF -> "Off ✗"; Card.NONE -> "none" }
                cardChip.setTextColor(when (e.card) { Card.ASSIST -> Color.GREEN; Card.OFF -> Color.RED; Card.NONE -> Color.WHITE })
            }
        }
        if (showDiag) diagText.text = diag.text(now, trigger.describe(now),
            "Mic ${micChip.text} · quiet ${if (quiet.canPrompt(now)) "no" else "until " + AssistRow.time(quiet.quietUntil).takeLast(8)} · dialogue ${dialogue.state.name.lowercase()} · override ${cardOverride?.name?.lowercase() ?: "none"}")
        if (!quiet.canPrompt(now)) status("Quiet until ${AssistRow.time(quiet.quietUntil).takeLast(8).take(5)}.")
    }

    private fun offer() {
        if (dialogue.active) return
        trigger.conversationStarted()
        act(dialogue.offer())
    }

    // ---------------- dialogue actions ----------------

    private fun windowMs() = prefs.micWindowSec * 1000L

    private fun act(outs: List<Out>) {
        var expectsInput = false
        for (o in outs) when (o) {
            is Out.Say -> { events.add("say: ${o.text}"); voice.say(o.text, o.listen, windowMs()); status(o.text); if (o.listen) expectsInput = true }
            Out.CloseMic -> voice.closeMic()
            Out.StartWorking -> { working = true; voice.muted = true; clicker.start(); expectsInput = true }
            Out.StopWorking -> { working = false; clicker.stop(); voice.muted = false; voice.resume() }
            Out.WatchLabel -> startLabelWatch()
            Out.StopWatchingLabel -> { watchJob?.cancel(); watchJob = null }
            Out.Measure -> measure()
            Out.Photo -> photo()
            is Out.AskModel -> askModel(o)
            is Out.Save -> save(o.record, o.ref)
            Out.Ended -> { trigger.conversationEnded(System.currentTimeMillis()); status("Ready.") }
        }
        if (dialogue.active && !expectsInput && !working && outs.isNotEmpty() && outs.none { it is Out.Ended }) {
            // The dialogue is waiting on the operator but said nothing new: keep listening.
            voice.openMic(windowMs())
        }
        if (dialogue.project.isNotEmpty() && dialogue.project != prefs.project) { prefs.project = dialogue.project; reloadEntries() }
        if (dialogue.operator != prefs.operator) prefs.operator = dialogue.operator
    }

    private suspend fun still(): File? {
        val ic = imageCapture ?: return null
        val f = File(cacheDir, "still_${System.currentTimeMillis()}.jpg")
        busyCapture = true
        return try {
            suspendCancellableCoroutine { cont ->
                ic.takePicture(ImageCapture.OutputFileOptions.Builder(f).build(), ContextCompat.getMainExecutor(this),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(r: ImageCapture.OutputFileResults) { cont.resume(f) }
                        override fun onError(e: ImageCaptureException) { cont.resume(null) }
                    })
            }
        } finally { busyCapture = false }
    }

    private fun newRef(o: Any): String { val k = "r${++refN}"; refs[k] = o; if (refs.size > 20) refs.remove(refs.keys.first()); return k }

    private fun measure() = lifecycleScope.launch {
        delay(1500)   // let hands move away
        val f = still() ?: run { act(dialogue.measured(Dialogue.Measured(null, "the camera did not take a picture", null))); return@launch }
        val shot = withContext(Dispatchers.Default) { vision.analyse(f, prefs.layout(), entries, readLabels = false, measure = true) }
        f.delete()
        val main = shot.pieces.firstOrNull()
        val dims = main?.let { listOf(it.lengthMm, it.widthMm) }
        if (shot.pieces.size > 1) status("${shot.pieces.size} pieces: reporting the largest.")
        act(dialogue.measured(Dialogue.Measured(dims, shot.failure, newRef(shot))))
    }

    private fun photo() = lifecycleScope.launch {
        delay(1500)
        val f = still()
        if (f == null) { act(dialogue.photoTaken(null, "camera error")); return@launch }
        val bytes = withContext(Dispatchers.IO) { f.readBytes().also { f.delete() } }
        act(dialogue.photoTaken(newRef(bytes)))
    }

    /** Look for a label every couple of seconds until a match, the operator says the ID, or the window ends. */
    private fun startLabelWatch() {
        watchJob?.cancel()
        watchJob = lifecycleScope.launch {
            var tries = 0
            var hinted = false
            var askedCloud = false
            while (isActive && dialogue.state == Dialogue.State.ID_WAIT) {
                delay(1500)
                if (working || busyCapture) continue
                val f = still() ?: continue
                val shot = withContext(Dispatchers.Default) { vision.analyse(f, prefs.layout(), entries, readLabels = true, measure = false) }
                f.delete(); shot.release()
                if (!isActive || dialogue.state != Dialogue.State.ID_WAIT) break
                tries++
                val list = entries
                val hit = shot.labels.firstOrNull { it.match?.status == MatchStatus.MATCHED || it.match?.status == MatchStatus.FUZZY }
                    ?: if (list.isEmpty()) shot.labels.firstOrNull()?.let { it.copy(match = MatchResult(MatchStatus.FUZZY,
                        normalize(it.text.lines().first()), it.source, 0.0, detail = "no sample list loaded")) } else null
                if (hit != null) { act(dialogue.labelRead(Dialogue.LabelRead(hit.text, hit.source, hit.match, newRef(hit.cropJpeg)))); break }
                // Hard case: a cassette or slide is there but the phone can't read it. One small crop to the cloud.
                if (!askedCloud && shot.unreadCrops.isNotEmpty() && prefs.cloudEnabled && tokens.isSet()) {
                    askedCloud = true
                    val (source, crop) = shot.unreadCrops.first()
                    act(listOf(Out.StartWorking))
                    val text = withContext(Dispatchers.IO) { CloudModel(prefs.endpoint, tokens::get).readLabel(crop) }
                    act(listOf(Out.StopWorking))
                    if (text != null) {
                        val m = if (list.isEmpty()) MatchResult(MatchStatus.FUZZY, normalize(text), source, 0.0, detail = "read by cloud model, no sample list")
                                else matchSample(mapOf(source to listOf(text)), list)
                        val out = dialogue.labelRead(Dialogue.LabelRead(text, "$source (cloud)", m, newRef(crop)))
                        if (out.isNotEmpty()) { act(out); break }
                    }
                }
                if (tries >= 3 && !hinted) {
                    hinted = true
                    val why = when {
                        list.isEmpty() -> "I have no sample list for project ${dialogue.project.ifEmpty { "unknown" }}."
                        shot.labels.isNotEmpty() -> "I read ${shot.labels.first().text.lines().first()}, but it is not in the sample list."
                        shot.seen.isNotEmpty() -> "I see ${shot.seen}, but I can't read the ID."
                        else -> shot.failure ?: "I can't see a label."
                    }
                    act(listOf(Out.Say("$why Please say the sample ID.", true)))
                }
            }
        }
    }

    private fun askModel(o: Out.AskModel) = lifecycleScope.launch {
        val intent = if (prefs.cloudEnabled && tokens.isSet())
            withContext(Dispatchers.IO) { CloudModel(prefs.endpoint, tokens::get).intent(o.said, o.state) } else null
        act(dialogue.modelAnswer(intent?.intent, intent?.sampleId, intent?.dims))
    }

    private fun save(r: Record, ref: String?) = lifecycleScope.launch {
        val held = ref?.let { refs[it] }
        val saved = withContext(Dispatchers.Default) {
            val files = LinkedHashMap<String, ByteArray>()
            var flags = r.flags
            when (held) {
                is ByteArray -> files[if (r.kind == Record.Kind.SAMPLE_ID) "label" else "photo"] = held
                is Vision.Shot -> {
                    files["photo"] = held.photoJpeg
                    val work = held.work
                    if (work != null) {
                        val info = QcOverlay.Info(r.project, r.sampleId, AssistRow.time(r.createdAt), r.operator)
                        val overlay = QcOverlay.draw(work, held.pxPerMm, held.pieces, r.userDims, info)
                        files["overlay"] = Vision.jpegBytes(overlay, 88); overlay.release()
                        files["measurements"] = QcOverlay.json(held.pieces, r.userDims, info, held.pxPerMm).toByteArray()
                    }
                    if (held.pieces.size > 1) flags = flags + "${held.pieces.size} tissue pieces; AI values are the largest"
                }
            }
            queue.add(r.copy(flags = flags), files).also { events.add("saved ${it.kind.name.lowercase()} ${it.sampleId} files=${it.files.keys}") }
        }
        saved.files["overlay"]?.let { name -> BitmapFactory.decodeFile(File(queue.filesDir, name).absolutePath)?.let { thumb.setImageBitmap(it) } }
        refreshSyncChip()
        syncNow()
    }

    // ---------------- Drive ----------------

    private fun reloadEntries() {
        val project = prefs.project
        if (project.isEmpty()) { entries = emptyList(); return }
        entries = sync.cachedEntries(project)
        lifecycleScope.launch {
            val fresh = withContext(Dispatchers.IO) { runCatching { sync.loadEntries(project) }.getOrNull() }
            if (fresh != null && project == prefs.project) entries = fresh
        }
    }

    private var syncing = false
    private fun syncNow() {
        if (syncing) return
        syncing = true
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { sync.run() }.onSuccess { if (it > 0) events.add("synced $it") }.onFailure { events.add("sync failed: ${it.message}") } }
            syncing = false
            refreshSyncChip()
        }
    }

    // ---------------- testing ----------------

    private fun selfTest() {
        if (selfTesting || dialogue.active) return
        selfTesting = true
        reportPanel.visibility = android.view.View.GONE
        events.add("self-test started")
        val host = object : SelfTest.Host {
            override fun instruct(text: String) { voice.say(text, false, 0); status(text); events.add("test: $text") }
            override fun diagnostics() = diag
            override fun triggerCard() = trigger.card
            override suspend fun still() = this@AssistActivity.still()
            override fun vision() = vision
            override fun prefs() = prefs
            override fun tokens() = tokens
            override fun entriesCount() = entries.size
            override fun pendingCount() = queue.pendingCount()
            override fun signedIn(): String? = runCatching { auth.accessToken(); null }.getOrElse { it.message ?: "not signed in" }
            override fun listenOnce(windowMs: Long) = kotlinx.coroutines.CompletableDeferred<String?>().also { selfTestHeard = it; voice.openMic(windowMs) }
        }
        lifecycleScope.launch {
            val report = runCatching { SelfTest(host).run() }.getOrElse { "Self-test stopped: ${it.message}" }
            selfTesting = false
            voice.closeMic()
            lastReport = report
            events.add("self-test done\n$report")
            reportText.text = report
            reportPanel.visibility = android.view.View.VISIBLE
            status("Self-test finished.")
        }
    }

    /** Send the report and the recent event log (text only) by email, Chat, Drive etc. */
    private fun share(report: String) {
        val body = (if (report.isNotEmpty()) "$report\n\n" else "") + "--- recent events ---\n" + events.tail(300)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Grossing assistant test ${AssistRow.time(System.currentTimeMillis())}")
            .putExtra(Intent.EXTRA_TEXT, body), "Share test log"))
    }
}
