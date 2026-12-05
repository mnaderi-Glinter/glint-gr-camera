package com.glintlab.grosscam

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.FormBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Reply from the cloud service, see service/grosscam/app.py `_response`. */
data class CaptureReply(
    val captureId: String,
    val captureNumber: Int,
    val sampleId: String,
    val status: String,
    val needsAnswer: Boolean,
    val say: String,
) {
    companion object {
        fun from(j: JSONObject) = CaptureReply(
            captureId = j.getString("capture_id"),
            captureNumber = j.optInt("capture_number"),
            sampleId = j.optString("sample_id"),
            status = j.optString("status"),
            needsAnswer = j.optBoolean("needs_answer"),
            say = j.optString("say"),
        )
    }
}

class Api(private val baseUrl: String, private val apiKey: String) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)   // AI analysis + Drive uploads
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    @Throws(IOException::class)
    fun sendCapture(photo: File, projectId: String, operator: String): CaptureReply {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("project_id", projectId)
            .addFormDataPart("operator", operator)
            .addFormDataPart("image", photo.name, photo.asRequestBody("image/jpeg".toMediaType()))
            .build()
        return post(url("/v1/captures"), body)
    }

    @Throws(IOException::class)
    fun sendAnswer(captureId: String, text: String): CaptureReply {
        val body = FormBody.Builder().add("text", text).build()
        return post(url("/v1/captures/$captureId/answer"), body)
    }

    private fun post(url: String, body: okhttp3.RequestBody): CaptureReply {
        val req = Request.Builder().url(url).header("X-API-Key", apiKey).post(body).build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: $text")
            return CaptureReply.from(JSONObject(text))
        }
    }
}
