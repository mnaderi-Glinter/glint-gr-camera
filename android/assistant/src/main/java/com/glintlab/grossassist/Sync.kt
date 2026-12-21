package com.glintlab.grossassist

import com.glintlab.grosscam.core.GoogleRest
import com.glintlab.grosscam.core.SampleEntry
import com.glintlab.grosscam.core.assist.AssistRow
import com.glintlab.grosscam.core.assist.OfflineQueue
import com.glintlab.grosscam.core.assist.Record
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Uploads queued records as the signed-in lab account:
 *   <root>/<project>/<sample ID>/<time>_<kind>_<role>.jpg   (photo, QC overlay, label crop, measurements JSON)
 *   "Grossing log <project>" sheet in the project folder > tab "Assistant", one row per record.
 * Sample lists are only read, never changed; a local copy keeps ID matching working offline.
 */
class Sync(private val g: GoogleRest, private val prefs: Prefs, private val queue: OfflineQueue, private val cacheDir: File) {
    private val sheets = HashMap<String, Pair<String, String>>()   // project -> (folderId, sheetId)

    /** Blocking. Returns how many records were uploaded. Stops at the first network/auth failure. */
    fun run(): Int {
        var n = 0
        for (r in queue.pending()) {
            try {
                upload(r); n++
            } catch (e: Exception) {
                queue.markFailed(r, e.message ?: e.javaClass.simpleName)
                if (e is GoogleAuth.NeedsSignIn || e is java.io.IOException) break
            }
        }
        return n
    }

    private fun upload(r: Record) {
        val project = r.project.ifBlank { "no-project" }
        val (projectFolder, sheetId) = sheets.getOrPut(project) {
            val folder = g.getOrCreateFolder(prefs.rootFolderId, project)
            val sheet = g.createSheet(folder.id, "Grossing log $project")
            g.ensureTab(sheet, TAB, AssistRow.HEADER)
            folder.id to sheet
        }
        val sample = r.sampleId.ifBlank { "no-sample-id" }.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val folder = g.getOrCreateFolder(projectFolder, sample)
        val stamp = AssistRow.time(r.createdAt).replace(Regex("[^0-9]"), "").take(14)
        val links = LinkedHashMap<String, String>()
        links["folder"] = folder.link
        for ((role, _) in r.files) {
            val f = queue.file(r, role) ?: continue
            val mime = if (f.name.endsWith(".json")) "application/json" else "image/jpeg"
            val up = g.upload(folder.id, "${stamp}_${r.kind.name.lowercase()}_${role}.${f.extension}", f.readBytes(), mime)
            links[role] = up.link
        }
        g.appendRow(sheetId, TAB, AssistRow.values(r.copy(links = links)))
        queue.markSynced(r, links)
    }

    /** Read the project's sample lists (read-only) and keep a local copy for offline matching. */
    fun loadEntries(project: String): List<SampleEntry> {
        val (entries, _) = g.readSampleLists(prefs.listsFolderId, project)
        val arr = JSONArray(entries.map { e -> JSONObject().put("id", e.sampleId).put("aliases", JSONArray(e.aliases)) })
        File(cacheDir, "entries_$project.json").writeText(arr.toString())
        return entries
    }

    fun cachedEntries(project: String): List<SampleEntry> = runCatching {
        val a = JSONArray(File(cacheDir, "entries_$project.json").readText())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i); val al = o.getJSONArray("aliases")
            SampleEntry(o.getString("id"), (0 until al.length()).map { al.getString(it) })
        }
    }.getOrDefault(emptyList())

    companion object { const val TAB = "Assistant" }
}
