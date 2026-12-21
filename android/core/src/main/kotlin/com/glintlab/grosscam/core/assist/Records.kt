package com.glintlab.grosscam.core.assist

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * One confirmed thing the assistant saves: a sample ID, a measurement, a note or a gross photo.
 * Only label crops, photos of the table and text are kept: no faces, no raw audio.
 */
data class Record(
    val id: String = UUID.randomUUID().toString(),
    val kind: Kind,
    val createdAt: Long,
    val project: String,
    val sampleId: String = "",
    val operator: String = "",
    /** label / barcode / voice / typed / ai */
    val idSource: String = "",
    /** When the operator said "yes" to the read-back. */
    val confirmedAt: Long = 0,
    /** Camera-measured (cyan, "AI"; not for reporting until validated). Length, width in mm. */
    val aiDims: List<Double> = emptyList(),
    /** Operator-dictated (orange, "User"). Length, width, thickness? in mm. */
    val userDims: List<Double> = emptyList(),
    val note: String = "",
    val flags: List<String> = emptyList(),
    /** role ("photo", "overlay", "label", "measurements") -> file name inside the queue's files folder. */
    val files: Map<String, String> = emptyMap(),
    val synced: Boolean = false,
    val syncError: String = "",
    /** Drive links after sync: role -> URL. */
    val links: Map<String, String> = emptyMap(),
) {
    enum class Kind { SAMPLE_ID, MEASUREMENT, NOTE, PHOTO }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("kind", kind.name).put("createdAt", createdAt).put("project", project)
        .put("sampleId", sampleId).put("operator", operator).put("idSource", idSource).put("confirmedAt", confirmedAt)
        .put("aiDims", JSONArray(aiDims)).put("userDims", JSONArray(userDims)).put("note", note)
        .put("flags", JSONArray(flags)).put("files", JSONObject(files)).put("synced", synced)
        .put("syncError", syncError).put("links", JSONObject(links))

    companion object {
        fun fromJson(j: JSONObject) = Record(
            id = j.getString("id"), kind = Kind.valueOf(j.getString("kind")), createdAt = j.getLong("createdAt"),
            project = j.optString("project"), sampleId = j.optString("sampleId"), operator = j.optString("operator"),
            idSource = j.optString("idSource"), confirmedAt = j.optLong("confirmedAt"),
            aiDims = doubles(j.optJSONArray("aiDims")), userDims = doubles(j.optJSONArray("userDims")),
            note = j.optString("note"), flags = strings(j.optJSONArray("flags")), files = map(j.optJSONObject("files")),
            synced = j.optBoolean("synced"), syncError = j.optString("syncError"), links = map(j.optJSONObject("links")),
        )

        private fun doubles(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getDouble(it) }
        private fun strings(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }
        private fun map(o: JSONObject?) = if (o == null) emptyMap() else o.keys().asSequence().associateWith { o.getString(it) }
    }
}

/**
 * Everything is saved here first, then uploaded when Wi-Fi and Google sign-in allow. Survives restarts.
 * The screen shows a "not synced" sign while [pendingCount] > 0.
 */
class OfflineQueue(root: File) {
    private val recordsDir = File(root, "records").apply { mkdirs() }
    val filesDir = File(root, "files").apply { mkdirs() }

    @Synchronized
    fun add(r: Record, attachments: Map<String, ByteArray> = emptyMap(), ext: (String) -> String = { if (it == "measurements") "json" else "jpg" }): Record {
        val names = attachments.mapValues { (role, bytes) ->
            val name = "${r.id}_$role.${ext(role)}"
            writeAtomic(File(filesDir, name), bytes)
            name
        }
        val saved = r.copy(files = r.files + names)
        put(saved)
        return saved
    }

    @Synchronized
    fun put(r: Record) = writeAtomic(File(recordsDir, "${r.id}.json"), r.toJson().toString(2).toByteArray())

    @Synchronized
    fun all(): List<Record> = recordsDir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { f -> runCatching { Record.fromJson(JSONObject(f.readText())) }.getOrNull() }
        .sortedBy { it.createdAt }

    fun pending(): List<Record> = all().filter { !it.synced }
    fun pendingCount(): Int = pending().size

    fun file(r: Record, role: String): File? = r.files[role]?.let { File(filesDir, it) }?.takeIf { it.exists() }

    @Synchronized
    fun markSynced(r: Record, links: Map<String, String>) = put(r.copy(synced = true, syncError = "", links = links))

    @Synchronized
    fun markFailed(r: Record, why: String) = put(r.copy(syncError = why.take(300)))

    private fun writeAtomic(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }
}

/** The "Assistant" tab of the project's Grossing log sheet: one row per saved record. */
object AssistRow {
    val HEADER = listOf(
        "Date/time", "Project", "Sample ID", "Kind", "ID source", "ID confirmed at",
        "AI length (mm)", "AI width (mm)", "User length (mm)", "User width (mm)", "User thickness (mm)",
        "Note", "Operator", "Flags", "Sample folder", "Photo", "QC overlay", "Label crop", "Record ID",
    )

    fun time(ms: Long): String = if (ms <= 0) "" else SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        .apply { timeZone = TimeZone.getDefault() }.format(Date(ms))

    private fun link(url: String?, label: String) =
        if (url.isNullOrBlank()) "" else "=HYPERLINK(\"${url.replace("\"", "")}\",\"$label\")"

    private fun safe(s: String) = if (s.isNotEmpty() && s[0] in "=+-@") "'$s" else s
    private fun d(l: List<Double>, i: Int) = l.getOrNull(i)?.let { ReadBack.mm(it) }.orEmpty()

    fun values(r: Record): List<String> = listOf(
        time(r.createdAt), r.project, safe(r.sampleId), r.kind.name.lowercase().replace('_', ' '), r.idSource, time(r.confirmedAt),
        d(r.aiDims, 0), d(r.aiDims, 1), d(r.userDims, 0), d(r.userDims, 1), d(r.userDims, 2),
        safe(r.note), r.operator, (r.flags + if (r.aiDims.isNotEmpty()) listOf("AI values not for reporting") else emptyList()).joinToString("; "),
        link(r.links["folder"], "folder"), link(r.links["photo"], "photo"), link(r.links["overlay"], "QC overlay"),
        link(r.links["label"], "label"), r.id,
    )
}
