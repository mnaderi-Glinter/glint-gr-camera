package com.glintlab.grossassist

import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.glintlab.grosscam.core.assist.CloudModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Admin screen (setup and testing only; at the station nobody touches the phone).
 * The device token is typed or pasted here once and stored encrypted; it is never shown again.
 */
class SettingsActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var tokens: TokenStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this); tokens = TokenStore(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40) }
        fun label(s: String) = TextView(this).apply { text = s; textSize = 16f; setPadding(0, 24, 0, 4) }.also { col.addView(it) }
        fun field(v: String, hint: String, type: Int = InputType.TYPE_CLASS_TEXT) =
            EditText(this).apply { setText(v); this.hint = hint; inputType = type }.also { col.addView(it) }

        label("Project (e.g. 26-436)")
        val project = field(prefs.project, "26-436")
        label("Operator")
        val operator = field(prefs.operator, "name")
        label("Mic window after each question (30-60 s)")
        val window = field(prefs.micWindowSec.toString(), "45", InputType.TYPE_CLASS_NUMBER)
        label("Camera zoom")
        val zoom = field(prefs.zoom.toString(), "2.0", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)

        label("Cloud model (hard cases only)")
        val cloud = CheckBox(this).apply { text = "Use cloud model when the phone can't work it out"; isChecked = prefs.cloudEnabled }.also { col.addView(it) }
        val tokenState = TextView(this).also { col.addView(it) }
        fun showTokenState() { tokenState.text = if (tokens.isSet()) "Device token: stored (encrypted on this phone)" else "Device token: not set" }
        showTokenState()
        val token = field("", "Paste device token", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val result = TextView(this)
        val row = LinearLayout(this)
        row.addView(Button(this).apply { text = "Save token"; setOnClickListener {
            val t = token.text.toString().trim()
            if (t.length < 16) { result.text = "That doesn't look like a device token." } else { tokens.set(t); token.setText(""); showTokenState(); result.text = "Saved." }
        } })
        row.addView(Button(this).apply { text = "Test connection"; setOnClickListener {
            result.text = "Testing…"
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) { CloudModel(prefs.endpoint, tokens::get).ask("Reply with the single word OK.", "ping", maxTokens = 5) }
                result.text = when (r) { is CloudModel.Reply.Ok -> "Connected: ${r.text.take(40)}"; is CloudModel.Reply.Failed -> "Failed: ${r.reason}" }
            }
        } })
        row.addView(Button(this).apply { text = "Remove token"; setOnClickListener { tokens.clear(); showTokenState(); result.text = "Removed." } })
        col.addView(row); col.addView(result)

        col.addView(Button(this).apply { text = "Save and close"; setOnClickListener {
            prefs.project = project.text.toString().trim()
            prefs.operator = operator.text.toString().trim()
            window.text.toString().toIntOrNull()?.let { prefs.micWindowSec = it }
            zoom.text.toString().toFloatOrNull()?.let { prefs.zoom = it }
            prefs.cloudEnabled = cloud.isChecked
            finish()
        } })
        setContentView(ScrollView(this).apply { addView(col, ViewGroup.LayoutParams(-1, -2)) })
    }
}
