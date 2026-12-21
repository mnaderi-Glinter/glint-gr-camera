package com.glintlab.grosscam.core.assist

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Hard cases only: the Glint Bedrock endpoint (Synaptima staging, Nova 2 Lite, no streaming).
 * POST {system, prompt, image_b64?, max_tokens} with "Authorization: Bearer <device token>".
 * The token comes from encrypted storage on the phone; it is never in the code or repo.
 * Every call has a hard timeout (~5 s) and failures come back as [Reply.Failed], so the
 * app always has an on-phone fallback.
 */
class CloudModel(
    private val endpoint: String,
    private val token: () -> String?,
    timeoutMs: Long = 5_000,
    private val http: OkHttpClient = OkHttpClient.Builder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build(),
) {
    sealed class Reply {
        data class Ok(val text: String) : Reply()
        data class Failed(val reason: String) : Reply()
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://lakh968jz5.execute-api.us-west-2.amazonaws.com/infer"
        const val MAX_IMAGE_BYTES = 140_000   // base64 grows ~4/3; server limit is 200 KB per request
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }

    /** Blocking; background thread. */
    fun ask(system: String, prompt: String, image: ByteArray? = null, maxTokens: Int = 200): Reply {
        val t = token()?.trim()
        if (t.isNullOrEmpty()) return Reply.Failed("no device token set")
        if (image != null && image.size > MAX_IMAGE_BYTES) return Reply.Failed("image too large")
        val body = JSONObject().put("system", system).put("prompt", prompt).put("max_tokens", maxTokens)
        if (image != null) body.put("image_b64", Base64.getEncoder().encodeToString(image))
        val req = Request.Builder().url(endpoint).header("Authorization", "Bearer $t").post(body.toString().toRequestBody(JSON)).build()
        return try {
            http.newCall(req).execute().use { r ->
                val s = r.body?.string().orEmpty()
                when {
                    r.code == 401 || r.code == 403 -> Reply.Failed("device token rejected (${r.code})")
                    r.code == 413 -> Reply.Failed("request too large")
                    r.code == 429 -> Reply.Failed("daily limit reached")
                    !r.isSuccessful -> Reply.Failed("server error ${r.code}")
                    else -> textOf(s)?.let { Reply.Ok(it) } ?: Reply.Failed("empty answer")
                }
            }
        } catch (e: java.io.InterruptedIOException) {
            Reply.Failed("timed out")
        } catch (e: Exception) {
            Reply.Failed(e.message ?: "network error")
        }
    }

    /** The answer text, whatever the field is called. */
    internal fun textOf(body: String): String? {
        val j = runCatching { JSONObject(body) }.getOrNull() ?: return body.trim().ifEmpty { null }
        for (k in listOf("text", "output", "completion", "answer", "content", "result")) {
            val v = j.opt(k) ?: continue
            when (v) {
                is String -> if (v.isNotBlank()) return v.trim()
                is JSONObject -> textOf(v.toString())?.let { return it }
                is org.json.JSONArray -> if (v.length() > 0) textOf(v.get(0).let { if (it is String) JSONObject().put("text", it) else it }.toString())?.let { return it }
            }
        }
        return null
    }

    // ---------------- prompts ----------------

    data class Intent(val intent: String, val sampleId: String?, val dims: List<Double>?)

    /** What did the operator mean? Text only, short prompt. */
    fun intent(said: String, state: String): Intent? {
        val system = "You route voice commands for a pathology grossing assistant. Reply with one line of JSON only: " +
            "{\"intent\":\"measure|record_id|note|photo|done|other|unknown\",\"sample_id\":string|null,\"dims_mm\":[numbers]|null}. " +
            "record_id if they state or want to record a sample ID; measure if they want or state a size; done if they want to stop."
        val r = ask(system, "Dialogue step: $state. Operator said: \"${said.take(300)}\"", maxTokens = 80)
        return (r as? Reply.Ok)?.let { parseIntent(it.text) }
    }

    /** Read a sample label from a small crop. Returns the label text or null. */
    fun readLabel(cropJpeg: ByteArray): String? {
        val system = "You read printed or handwritten labels on pathology cassettes, slides and containers. " +
            "Reply with the label text exactly as written, one line, nothing else. Reply NONE if unreadable."
        val r = ask(system, "Read this label.", cropJpeg, maxTokens = 60)
        return (r as? Reply.Ok)?.text?.lines()?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("NONE", true) }
    }

    internal fun parseIntent(text: String): Intent? {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val j = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() ?: return null
        val dims = j.optJSONArray("dims_mm")?.let { a -> (0 until a.length()).mapNotNull { a.optDouble(it).takeIf { d -> !d.isNaN() && d > 0 } } }
        return Intent(j.optString("intent", "unknown"), j.optString("sample_id").takeIf { it.isNotBlank() && it != "null" }, dims?.ifEmpty { null })
    }
}
