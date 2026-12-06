package com.glintlab.grosscam.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Minimal Drive v3 + Sheets v4 REST client. Runs on the phone with the signed-in user's
 * OAuth access token, so files are created as that user in the Lab shared drive.
 * Blocking calls: use from a background thread.
 */
class GoogleRest(
    private val token: () -> String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build(),
    private val driveBase: String = "https://www.googleapis.com",
    private val sheetsBase: String = "https://sheets.googleapis.com",
) {
    class HttpError(val code: Int, body: String) : IOException("HTTP $code: ${body.take(300)}")
    data class DriveFile(val id: String, val name: String, val link: String, val mimeType: String = "")

    companion object {
        const val FOLDER = "application/vnd.google-apps.folder"
        const val SHEET = "application/vnd.google-apps.spreadsheet"
        const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        fun q(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")
        private fun projectRegex(project: String) = Regex("(^|[^0-9])${Regex.escape(project)}([^0-9]|$)")
    }

    private fun call(req: Request.Builder): JSONObject {
        val r = req.header("Authorization", "Bearer ${token()}").build()
        http.newCall(r).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw HttpError(resp.code, body)
            return if (body.isBlank()) JSONObject() else JSONObject(body)
        }
    }

    private fun get(url: HttpUrl) = call(Request.Builder().url(url).get())
    private fun post(url: HttpUrl, body: RequestBody) = call(Request.Builder().url(url).post(body))
    private fun json(o: Any) = o.toString().toRequestBody(JSON)

    // ---------------- Drive ----------------
    private fun drive(path: String) = "$driveBase/$path".toHttpUrl().newBuilder()
        .addQueryParameter("supportsAllDrives", "true")

    fun list(query: String): List<DriveFile> {
        val out = mutableListOf<DriveFile>()
        var page: String? = null
        do {
            val url = drive("drive/v3/files")
                .addQueryParameter("q", query)
                .addQueryParameter("includeItemsFromAllDrives", "true")
                .addQueryParameter("corpora", "allDrives")
                .addQueryParameter("pageSize", "200")
                .addQueryParameter("fields", "nextPageToken,files(id,name,webViewLink,mimeType)")
                .apply { page?.let { addQueryParameter("pageToken", it) } }.build()
            val res = get(url)
            val files = res.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) files.getJSONObject(i).let {
                out += DriveFile(it.getString("id"), it.getString("name"), it.optString("webViewLink"), it.optString("mimeType"))
            }
            page = res.optString("nextPageToken").ifBlank { null }
        } while (page != null)
        return out
    }

    fun getOrCreateFolder(parentId: String, name: String): DriveFile {
        list("'${q(parentId)}' in parents and name = '${q(name)}' and mimeType = '$FOLDER' and trashed = false")
            .firstOrNull()?.let { return it }
        val meta = JSONObject().put("name", name).put("mimeType", FOLDER).put("parents", JSONArray().put(parentId))
        val f = post(drive("drive/v3/files").addQueryParameter("fields", "id,name,webViewLink").build(), json(meta))
        return DriveFile(f.getString("id"), f.getString("name"), f.optString("webViewLink"))
    }

    fun upload(folderId: String, name: String, bytes: ByteArray, mime: String = "image/jpeg"): DriveFile {
        val meta = JSONObject().put("name", name).put("parents", JSONArray().put(folderId))
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(json(meta))
            .addPart(bytes.toRequestBody(mime.toMediaType()))
            .build()
        val url = "$driveBase/upload/drive/v3/files".toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "multipart").addQueryParameter("supportsAllDrives", "true")
            .addQueryParameter("fields", "id,name,webViewLink").build()
        val f = post(url, body)
        return DriveFile(f.getString("id"), f.getString("name"), f.optString("webViewLink"))
    }

    /** File bytes; a Google Sheet is exported as .xlsx (read-only: the list itself is never changed). */
    fun download(f: DriveFile): ByteArray {
        val url = if (f.mimeType == SHEET)
            "$driveBase/drive/v3/files/${f.id}/export".toHttpUrl().newBuilder().addQueryParameter("mimeType", XLSX).build()
        else drive("drive/v3/files/${f.id}").addQueryParameter("alt", "media").build()
        val r = Request.Builder().url(url).get().header("Authorization", "Bearer ${token()}").build()
        http.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpError(resp.code, resp.body?.string().orEmpty())
            return resp.body!!.bytes()
        }
    }

    /** Sample lists for a project: Google Sheets and .xlsx files whose name contains the project ID,
     *  in the lists folder or in a sub-folder named for the project. */
    fun sampleListFiles(listsFolderId: String, project: String): List<DriveFile> {
        val re = projectRegex(project)
        val types = "(mimeType = '$SHEET' or mimeType = '$XLSX')"
        val direct = list("'${q(listsFolderId)}' in parents and $types and name contains '${q(project)}' and trashed = false")
            .filter { re.containsMatchIn(it.name) }
        val nested = list("'${q(listsFolderId)}' in parents and mimeType = '$FOLDER' and name contains '${q(project)}' and trashed = false")
            .filter { re.containsMatchIn(it.name) }
            .flatMap { list("'${q(it.id)}' in parents and $types and trashed = false") }
        return (direct + nested).distinctBy { it.id }
    }

    /** Sample entries from every list file for the project. */
    fun readSampleLists(listsFolderId: String, project: String): Pair<List<SampleEntry>, List<String>> {
        val files = sampleListFiles(listsFolderId, project)
        val tabs = files.flatMap { f -> runCatching { Xlsx.read(download(f)) }.getOrDefault(emptyList()) }
        return SampleLists.entries(tabs, project) to files.map { it.name }
    }

    fun rename(fileId: String, name: String) {
        call(Request.Builder().url(drive("drive/v3/files/$fileId").build())
            .patch(json(JSONObject().put("name", name))))
    }

    // ---------------- Sheets ----------------
    private fun sheets(path: String) = "$sheetsBase/v4/spreadsheets/$path".toHttpUrl().newBuilder()
    private fun range(tab: String, a1: String) = "'${tab.replace("'", "''")}'!$a1"

    /** Google Sheet in the sample-lists folder (or below it, one level) whose name contains the project ID. */
    fun findStudySheet(listsFolderId: String, project: String, idsTab: String): String? {
        val re = projectRegex(project)
        val direct = list("'${q(listsFolderId)}' in parents and mimeType = '$SHEET' and name contains '${q(project)}' and trashed = false")
        val nested = if (direct.isNotEmpty()) emptyList() else
            list("'${q(listsFolderId)}' in parents and mimeType = '$FOLDER' and name contains '${q(project)}' and trashed = false")
                .flatMap { list("'${q(it.id)}' in parents and mimeType = '$SHEET' and trashed = false") }
        val files = (direct.filter { re.containsMatchIn(it.name) } + nested)
        return files.firstOrNull { idsTab in tabNames(it.id) }?.id ?: files.firstOrNull()?.id
    }

    fun createSheet(folderId: String, name: String): String {
        list("'${q(folderId)}' in parents and name = '${q(name)}' and mimeType = '$SHEET' and trashed = false")
            .firstOrNull()?.let { return it.id }
        val meta = JSONObject().put("name", name).put("mimeType", SHEET).put("parents", JSONArray().put(folderId))
        return post(drive("drive/v3/files").addQueryParameter("fields", "id").build(), json(meta)).getString("id")
    }

    fun tabNames(sheetId: String): List<String> {
        val res = get(sheets(sheetId).addQueryParameter("fields", "sheets.properties.title").build())
        val arr = res.optJSONArray("sheets") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it).getJSONObject("properties").getString("title") }
    }

    fun values(sheetId: String, a1: String): List<List<String>> {
        val res = get(sheets("$sheetId/values/").addPathSegment(a1).build())
        val rows = res.optJSONArray("values") ?: return emptyList()
        return (0 until rows.length()).map { i ->
            val r = rows.getJSONArray(i); (0 until r.length()).map { r.optString(it) }
        }
    }

    /** Column A = Glint sample ID; further columns = aliases (client IDs, animal IDs). */
    fun readEntries(sheetId: String, idsTab: String): List<SampleEntry> {
        if (idsTab !in tabNames(sheetId)) return emptyList()
        return values(sheetId, range(idsTab, "A2:Z")).mapNotNull { r ->
            val id = r.firstOrNull()?.trim().orEmpty()
            if (id.isEmpty()) null else SampleEntry(id, r.drop(1).map { it.trim() }.filter { it.isNotEmpty() })
        }
    }

    fun ensureTab(sheetId: String, tab: String, header: List<String>) {
        if (tab in tabNames(sheetId)) return
        val add = JSONObject().put("addSheet", JSONObject().put("properties",
            JSONObject().put("title", tab).put("gridProperties", JSONObject().put("frozenRowCount", 1))))
        post(sheets("$sheetId:batchUpdate").build(), json(JSONObject().put("requests", JSONArray().put(add))))
        put(sheetId, range(tab, "A1"), header, raw = true)
    }

    fun nextCaptureNumber(sheetId: String, tab: String): Int =
        (values(sheetId, range(tab, "A2:A")).mapNotNull { it.firstOrNull()?.toIntOrNull() }.maxOrNull() ?: 0) + 1

    /** Returns the sheet row number written. */
    fun appendRow(sheetId: String, tab: String, row: List<String>): Int {
        val url = sheets("$sheetId/values/").addPathSegment("${range(tab, "A1")}:append")
            .addQueryParameter("valueInputOption", "USER_ENTERED")
            .addQueryParameter("insertDataOption", "INSERT_ROWS").build()
        val res = post(url, json(JSONObject().put("values", JSONArray().put(JSONArray(row)))))
        val updated = res.optJSONObject("updates")?.optString("updatedRange").orEmpty()
        return Regex("![A-Z]+(\\d+)").find(updated)?.groupValues?.get(1)?.toInt() ?: -1
    }

    fun updateRow(sheetId: String, tab: String, rowNumber: Int, row: List<String>) =
        put(sheetId, range(tab, "A$rowNumber"), row, raw = false)

    private fun put(sheetId: String, a1: String, row: List<String>, raw: Boolean) {
        val url = sheets("$sheetId/values/").addPathSegment(a1)
            .addQueryParameter("valueInputOption", if (raw) "RAW" else "USER_ENTERED").build()
        call(Request.Builder().url(url).put(json(JSONObject().put("values", JSONArray().put(JSONArray(row))))))
    }
}
