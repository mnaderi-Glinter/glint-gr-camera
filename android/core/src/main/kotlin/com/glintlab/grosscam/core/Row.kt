package com.glintlab.grosscam.core

/** One row per capture in the study sheet's "Grossing" tab. Columns A-D are as Misa specified. */
object Row {
    val HEADER = listOf(
        "Capture #",          // A
        "Cassette text",      // B
        "Slide text",         // C
        "Container text",     // D
        "Barcode",            // E
        "Dictated ID",        // F
        "Sample ID",          // G
        "Match status",       // H
        "ID source",          // I
        "Tissue length (mm)", // J
        "Tissue width (mm)",  // K
        "Tissue area (mm2)",  // L
        "Tissue pieces",      // M
        "Objects seen",       // N
        "Sample folder",      // O
        "Overview image",     // P
        "Annotated image",    // Q
        "Work area image",    // R
        "Date/time",          // S
        "Project",            // T
        "Operator",           // U
        "Flags",              // V
    )

    data class Capture(
        val captureNumber: Int,
        val cassetteText: String = "",
        val slideText: String = "",
        val containerText: String = "",
        val barcode: String = "",
        val dictated: String = "",
        val match: MatchResult? = null,
        val tissue: TissueResult? = null,
        val objectsSeen: String = "",
        val folderLink: String = "",
        val overviewLink: String = "",
        val annotatedLink: String = "",
        val tissueLink: String = "",
        val dateTime: String = "",
        val project: String = "",
        val operator: String = "",
        val extraFlags: List<String> = emptyList(),
    )

    private fun link(url: String, label: String) =
        if (url.isBlank()) "" else "=HYPERLINK(\"${url.replace("\"", "")}\",\"${label.replace("\"", "")}\")"

    private fun mm(v: Double) = "%.1f".format(java.util.Locale.US, v)

    /** Plain cell values, in HEADER order. Text from OCR is prefixed with ' when it would parse as a formula. */
    fun values(c: Capture): List<String> {
        val pieces = c.tissue?.pieces.orEmpty()
        val main = pieces.maxByOrNull { it.areaMm2 }
        fun safe(s: String) = if (s.startsWith("=") || s.startsWith("+") || s.startsWith("-") || s.startsWith("@")) "'$s" else s
        val flags = (c.tissue?.flags.orEmpty() + c.extraFlags).distinct()
        return listOf(
            c.captureNumber.toString(),
            safe(c.cassetteText), safe(c.slideText), safe(c.containerText),
            safe(c.barcode), safe(c.dictated),
            c.match?.sampleId ?: "",
            c.match?.status?.name ?: "",
            c.match?.source ?: "",
            main?.let { mm(it.lengthMm) } ?: "",
            main?.let { mm(it.widthMm) } ?: "",
            if (pieces.isEmpty()) "" else mm(pieces.sumOf { it.areaMm2 }),
            if (c.tissue == null) "" else pieces.size.toString(),
            c.objectsSeen,
            link(c.folderLink, "folder"),
            link(c.overviewLink, "overview"),
            link(c.annotatedLink, "annotated"),
            link(c.tissueLink, "work area"),
            c.dateTime, c.project, c.operator,
            flags.joinToString("; "),
        )
    }
}
