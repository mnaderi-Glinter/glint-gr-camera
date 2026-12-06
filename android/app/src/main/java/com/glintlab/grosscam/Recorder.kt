package com.glintlab.grosscam

import com.glintlab.grosscam.core.GoogleRest
import com.glintlab.grosscam.core.Row
import com.glintlab.grosscam.core.SampleEntry

/**
 * Writes one capture to Google Drive and the study sheet, as the signed-in user:
 *   <root>/<project>/<capture#>_<sampleID>/<capture#>_<sampleID>_overview.jpg, ..._workarea.jpg, ..._annotated.jpg
 *   study sheet (in the sample-lists folder, name contains the project ID) > tab "Grossing", one row per capture.
 * If no study Google Sheet exists, a "Grossing log <project>" sheet is created in the project folder.
 */
class Recorder(private val g: GoogleRest, private val settings: Settings) {

    data class Study(val projectFolderId: String, val sheetId: String, val sheetIsStudy: Boolean, val entries: List<SampleEntry>)

    private val studies = mutableMapOf<String, Study>()

    /** Cached per project; pass refresh = true to re-read the sample list. Blocking. */
    @Synchronized
    fun study(project: String, refresh: Boolean = false): Study {
        if (!refresh) studies[project]?.let { return it }
        val folder = g.getOrCreateFolder(settings.rootFolderId, project)
        val studySheet = g.findStudySheet(settings.listsFolderId, project, settings.idsTab)
        val sheetId = studySheet ?: g.createSheet(folder.id, "Grossing log $project")
        val entries = studySheet?.let { g.readEntries(it, settings.idsTab) }.orEmpty()
        g.ensureTab(sheetId, settings.grossingTab, Row.HEADER)
        return Study(folder.id, sheetId, studySheet != null, entries).also { studies[project] = it }
    }

    /** Uploads the images and appends the row. Returns the capture number. Blocking. */
    fun record(project: String, overviewJpeg: ByteArray, a: Analyzer.Result, base: Row.Capture): Int {
        val s = study(project)
        val n = g.nextCaptureNumber(s.sheetId, settings.grossingTab)
        val sid = base.match?.sampleId?.ifBlank { null } ?: "UNMATCHED"
        val prefix = "%04d_%s".format(n, sid.replace(Regex("[^A-Za-z0-9_.-]"), "_"))
        val folder = g.getOrCreateFolder(s.projectFolderId, prefix)
        val overview = g.upload(folder.id, "${prefix}_overview.jpg", overviewJpeg)
        val tissue = a.tissueJpeg?.let { g.upload(folder.id, "${prefix}_workarea.jpg", it) }
        val annotated = a.annotatedJpeg?.let { g.upload(folder.id, "${prefix}_annotated.jpg", it) }
        val flags = base.extraFlags + (if (s.entries.isEmpty()) listOf("no sample list (tab '${settings.idsTab}') for $project") else emptyList())
        val row = base.copy(
            captureNumber = n, folderLink = folder.link, overviewLink = overview.link,
            tissueLink = tissue?.link.orEmpty(), annotatedLink = annotated?.link.orEmpty(), extraFlags = flags,
        )
        g.appendRow(s.sheetId, settings.grossingTab, Row.values(row))
        return n
    }
}
