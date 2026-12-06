package com.glintlab.grosscam.core

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/** A sheet tab as a grid of cell texts. */
data class Tab(val name: String, val rows: List<List<String>>)

/** Minimal .xlsx reader (values only): enough to read client sample lists without converting them. */
object Xlsx {
    fun read(bytes: ByteArray): List<Tab> {
        val parts = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name.endsWith(".xml") || e.name.endsWith(".rels")) parts[e.name.removePrefix("/")] = z.readBytes()
            }
        }
        val shared = parts["xl/sharedStrings.xml"]?.let { doc(it) }?.let { d ->
            d.getElementsByTagNameNS("*", "si").let { list -> (0 until list.length).map { text(list.item(it) as Element) } }
        }.orEmpty()
        val rels = parts["xl/_rels/workbook.xml.rels"]?.let { doc(it) }?.getElementsByTagNameNS("*", "Relationship")?.let { l ->
            (0 until l.length).associate { (l.item(it) as Element).let { r -> r.getAttribute("Id") to r.getAttribute("Target") } }
        }.orEmpty()
        val wb = parts["xl/workbook.xml"]?.let { doc(it) } ?: return emptyList()
        val sheets = wb.getElementsByTagNameNS("*", "sheet")
        return (0 until sheets.length).mapNotNull { i ->
            val s = sheets.item(i) as Element
            val rid = s.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
            val target = rels[rid]?.removePrefix("/")?.let { if (it.startsWith("xl/")) it else "xl/$it" } ?: "xl/worksheets/sheet${i + 1}.xml"
            parts[target]?.let { Tab(s.getAttribute("name"), grid(doc(it), shared)) }
        }
    }

    private fun grid(d: org.w3c.dom.Document, shared: List<String>): List<List<String>> {
        val out = ArrayList<List<String>>()
        val rows = d.getElementsByTagNameNS("*", "row")
        for (i in 0 until rows.length) {
            val row = rows.item(i) as Element
            val rIdx = row.getAttribute("r").toIntOrNull()?.minus(1) ?: out.size
            while (out.size < rIdx) out += emptyList<String>()
            val cells = sortedMapOf<Int, String>()
            val cs = row.getElementsByTagNameNS("*", "c")
            for (k in 0 until cs.length) {
                val c = cs.item(k) as Element
                val col = colIndex(c.getAttribute("r")) ?: (cells.lastKey()?.plus(1) ?: 0)
                val v = c.getElementsByTagNameNS("*", "v").item(0)?.textContent.orEmpty()
                val value = when (c.getAttribute("t")) {
                    "s" -> v.toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                    "inlineStr" -> (c.getElementsByTagNameNS("*", "is").item(0) as? Element)?.let(::text).orEmpty()
                    "b" -> if (v == "1") "TRUE" else "FALSE"
                    else -> v.toDoubleOrNull()?.let { n -> if (n == Math.floor(n) && kotlin.math.abs(n) < 1e15) n.toLong().toString() else v } ?: v
                }
                cells[col] = value.trim()
            }
            out += if (cells.isEmpty()) emptyList() else (0..cells.lastKey()).map { cells[it].orEmpty() }
        }
        return out
    }

    private fun colIndex(ref: String): Int? {
        val letters = ref.takeWhile { it.isLetter() }.uppercase()
        if (letters.isEmpty()) return null
        return letters.fold(0) { a, ch -> a * 26 + (ch - 'A' + 1) } - 1
    }

    private fun text(e: Element): String {
        val ts = e.getElementsByTagNameNS("*", "t")
        return (0 until ts.length).joinToString("") { ts.item(it).textContent }
    }

    private fun doc(bytes: ByteArray) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
}

/**
 * Turns client sample lists (any layout) into sample entries, without changing the lists.
 * In each tab: find the header row, keep the identifier columns whose values change from row
 * to row, and make one entry per data row. The sample ID is a Glint-style ID when the row has
 * one (starts with the project ID, or an Epredia "$study!@tissue" string), otherwise the most
 * unique identifier (plus the tissue, when the same animal appears in several tabs).
 * Every other identifier in the row becomes an alias for matching.
 */
object SampleLists {
    private val ID_HEADER = Regex("""(\bid\b|i\.d\.|#|\bno\.?$|number|animal|mouse|rat|subject|sample|specimen|block|slide|cassette|label|barcode|donor|patient|epredia|tissue id)""", RegexOption.IGNORE_CASE)
    private val TISSUE_HEADER = Regex("""^(tissue|organ|tissue type|sample type)$""", RegexOption.IGNORE_CASE)
    private val HEADER_WORDS = Regex("""(id|group|animal|tissue|sample|sex|strain|dose|date|organ|treatment|slide|block|#)""", RegexOption.IGNORE_CASE)

    fun entries(tabs: List<Tab>, project: String): List<SampleEntry> {
        val out = LinkedHashMap<String, Pair<String, MutableSet<String>>>()   // by normalized ID
        for (tab in tabs) for ((id, aliases) in fromTab(tab, project)) out.getOrPut(normalize(id)) { id to linkedSetOf() }.second += aliases
        return out.values.map { (id, a) -> SampleEntry(id, a.filter { normalize(it) != normalize(id) }) }
    }

    fun epredia(s: String): String? =
        Regex("""^\$?(.+?)!@(.+)$""").find(s.trim())?.let { "${it.groupValues[1].trim()} ${it.groupValues[2].trim()}" }

    private fun fromTab(tab: Tab, project: String): List<Pair<String, List<String>>> {
        val rows = tab.rows
        val h = rows.indexOfFirst { r -> r.count { it.isNotBlank() && HEADER_WORDS.containsMatchIn(it) && it.length <= 40 } >= 2 }
        if (h < 0) return glintIdsOnly(rows, project)
        val header = rows[h]
        val data = rows.drop(h + 1).filter { r -> r.count { it.isNotBlank() } >= 2 }
            .takeWhile { r -> r.count { it.isNotBlank() && HEADER_WORDS.matches(it) } < 2 }
        if (data.isEmpty()) return emptyList()
        val width = header.size
        fun col(i: Int) = data.map { it.getOrElse(i) { "" } }
        val idCols = (0 until width).filter { i ->
            val v = col(i).filter { it.isNotBlank() }
            ID_HEADER.containsMatchIn(header[i]) && v.toSet().size > 1 && v.size >= data.size / 2
        }
        val tissueCol = (0 until width).firstOrNull { TISSUE_HEADER.matches(header[it].trim()) }
        // Values shared by most rows (study code, project ID) identify nothing.
        val constant = data.flatten().filter { it.isNotBlank() }.groupingBy { it }.eachCount()
            .filter { data.size >= 3 && it.value >= data.size * 0.8 }.keys
        val uniqueCol = idCols.maxByOrNull { i -> col(i).toSet().size * 10 + (if (col(i).any { c -> c.any(Char::isLetter) && c.any(Char::isDigit) }) 5 else 0) }
        return data.mapNotNull { r ->
            val cells = r.map { it.trim() }
            val glint = cells.firstNotNullOfOrNull { c -> epredia(c) }
                ?: cells.firstOrNull { c -> normalize(c).startsWith(project) && normalize(c) != project && c.length <= 40 }
            val ids = idCols.mapNotNull { cells.getOrNull(it)?.ifBlank { null } }
            val main = uniqueCol?.let { cells.getOrNull(it)?.ifBlank { null } }
            val tissue = tissueCol?.let { cells.getOrNull(it)?.ifBlank { null } }
            val id = glint ?: main?.let { if (tissue != null && it.length < 4) "$it $tissue" else it } ?: return@mapNotNull null
            val aliases = (ids + listOfNotNull(main, glint) + cells.filter { epredia(it) == null && normalize(it).startsWith(project) && normalize(it).length > project.length })
                .map { it.trim() }.filter { it.isNotEmpty() && it.length <= 40 && it !in constant }.distinct()
            id to aliases
        }
    }

    /** No recognisable header: take any cell that looks like a Glint ID for this project. */
    private fun glintIdsOnly(rows: List<List<String>>, project: String) = rows.flatten().mapNotNull { c ->
        epredia(c) ?: c.takeIf { normalize(it).startsWith("$project-") && it.length <= 40 }
    }.distinct().map { it to emptyList<String>() }
}
