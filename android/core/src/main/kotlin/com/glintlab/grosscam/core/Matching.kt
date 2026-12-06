package com.glintlab.grosscam.core

/**
 * Match text read from labels (or dictated) against the study's Glint sample IDs.
 * Kotlin port of service/grosscam/matching.py; keep the two in step.
 */

/** Most trusted first. */
val SOURCE_TRUST = listOf("barcode", "slide", "cassette", "dictated", "container")

enum class MatchStatus { MATCHED, FUZZY, AMBIGUOUS, CONFLICT, UNMATCHED }

data class SampleEntry(val sampleId: String, val aliases: List<String> = emptyList()) {
    fun keys(): Set<String> = (listOf(sampleId) + aliases).map(::normalize).filter { it.isNotEmpty() }.toSet()
}

data class MatchResult(
    val status: MatchStatus,
    val sampleId: String = "",
    val source: String = "",
    val score: Double = 0.0,
    val alternatives: List<String> = emptyList(),
    val detail: String = "",
)

private val SEP = Regex("""[\s_\-/.:|,;]+""")
private val SPOKEN = mapOf(
    "dash" to "-", "hyphen" to "-", "minus" to "-", "underscore" to "_", "slash" to "/", "dot" to ".", "point" to ".",
)
private val FOLD = mapOf('O' to '0', 'Q' to '0', 'D' to '0', 'I' to '1', 'L' to '1', '|' to '1',
    'S' to '5', 'B' to '8', 'Z' to '2', 'G' to '6')

/** Upper-case, unify separators to '-', drop Epredia print control characters ($ !@). */
fun normalize(text: String): String {
    val t = text.uppercase().replace("$", " ").replace("!@", " ").replace("!", " ").replace("@", " ")
    return SEP.replace(t, "-").trim('-')
}

fun normalizeSpoken(text: String): String =
    normalize(text.split(Regex("\\s+")).joinToString(" ") { SPOKEN[it.lowercase()] ?: it })

/** Fold characters OCR and handwriting commonly confuse (5B vs 58, O vs 0...). */
fun fold(norm: String): String = norm.map { FOLD[it] ?: it }.joinToString("")

/** Similarity 0-100 (normalised Levenshtein). */
fun ratio(a: String, b: String): Double {
    if (a.isEmpty() && b.isEmpty()) return 100.0
    val d = levenshtein(a, b)
    return 100.0 * (1.0 - d.toDouble() / maxOf(a.length, b.length))
}

/** Best ratio of the shorter string against every same-length window of the longer one. */
fun partialRatio(short: String, long: String): Double {
    if (short.length > long.length) return partialRatio(long, short)
    if (short.isEmpty()) return 0.0
    var best = 0.0
    for (i in 0..(long.length - short.length)) {
        best = maxOf(best, ratio(short, long.substring(i, i + short.length)))
        if (best == 100.0) break
    }
    return best
}

private fun levenshtein(a: String, b: String): Int {
    var prev = IntArray(b.length + 1) { it }
    var cur = IntArray(b.length + 1)
    for (i in 1..a.length) {
        cur[0] = i
        for (j in 1..b.length) {
            cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        val t = prev; prev = cur; cur = t
    }
    return prev[b.length]
}

private data class Candidate(val sampleId: String, val source: String, val score: Double, val text: String)

private fun candidatesFor(text: String, source: String, entries: List<SampleEntry>, fuzzyMin: Double): List<Candidate> {
    val norm = if (source == "dictated") normalizeSpoken(text) else normalize(text)
    if (norm.isEmpty()) return emptyList()
    val padded = "-$norm-"
    val folded = fold(padded)
    val exact = mutableListOf<Pair<Int, Candidate>>()
    val fuzzy = mutableListOf<Candidate>()
    for (e in entries) {
        val keys = e.keys()
        // Keys under 3 characters (bare animal numbers) only count when they are the whole text.
        val hit = keys.firstOrNull { if (it.length < 3) norm == it else "-$it-" in padded }
        if (hit != null) {
            exact += hit.length to Candidate(e.sampleId, source, 100.0, text)
            continue
        }
        if (keys.any { it.length >= 4 && "-${fold(it)}-" in folded }) {
            fuzzy += Candidate(e.sampleId, source, 95.0, text)
            continue
        }
        val best = keys.filter { it.length >= 4 }.maxOfOrNull { k -> if (k.length <= norm.length) partialRatio(k, norm) else ratio(k, norm) } ?: 0.0
        if (best >= fuzzyMin) fuzzy += Candidate(e.sampleId, source, best, text)
    }
    if (exact.isNotEmpty()) {
        val longest = exact.maxOf { it.first }  // prefer 'G1-58-L' over a shorter key that also fits
        return exact.filter { it.first == longest }.map { it.second }
    }
    return fuzzy.sortedByDescending { it.score }
}

/** `reads` maps source ("barcode", "slide", ...) to the texts read from that source. */
fun matchSample(
    reads: Map<String, List<String>>,
    entries: List<SampleEntry>,
    fuzzyMin: Double = 88.0,
    fuzzyMargin: Double = 4.0,
): MatchResult {
    if (entries.isEmpty()) return MatchResult(MatchStatus.UNMATCHED, detail = "no sample list loaded for this project")

    val exactBySource = linkedMapOf<String, MutableSet<String>>()
    val fuzzy = mutableListOf<Candidate>()
    for (source in SOURCE_TRUST) {
        for (text in reads[source].orEmpty()) {
            for (c in candidatesFor(text, source, entries, fuzzyMin)) {
                if (c.score == 100.0) exactBySource.getOrPut(source) { linkedSetOf() } += c.sampleId else fuzzy += c
            }
        }
    }

    val allExact = exactBySource.values.flatten().toSet()
    if (allExact.isNotEmpty()) {
        for (source in SOURCE_TRUST) {
            val ids = exactBySource[source] ?: continue
            if (ids.size > 1) {
                return MatchResult(MatchStatus.AMBIGUOUS, source = source, alternatives = ids.sorted(),
                    detail = "$source text matches several IDs")
            }
            val sid = ids.first()
            val others = (allExact - sid).sorted()
            if (others.isNotEmpty()) {
                return MatchResult(MatchStatus.CONFLICT, sid, source, 100.0, others,
                    "$source says $sid; other labels say ${others.joinToString()}")
            }
            return MatchResult(MatchStatus.MATCHED, sid, source, 100.0)
        }
    }

    if (fuzzy.isNotEmpty()) {
        val sorted = fuzzy.sortedWith(compareBy({ -it.score }, { SOURCE_TRUST.indexOf(it.source) }))
        val top = sorted.first()
        val rivals = sorted.filter { it.sampleId != top.sampleId }
        if (rivals.isNotEmpty() && top.score - rivals.first().score < fuzzyMargin) {
            val alts = (listOf(top.sampleId) + rivals.filter { top.score - it.score < fuzzyMargin }.map { it.sampleId })
                .toSortedSet().toList()
            return MatchResult(MatchStatus.AMBIGUOUS, source = top.source, score = top.score, alternatives = alts,
                detail = "close fuzzy matches")
        }
        return MatchResult(MatchStatus.FUZZY, top.sampleId, top.source, top.score,
            detail = "read '${top.text}' (similarity ${top.score.toInt()})")
    }
    return MatchResult(MatchStatus.UNMATCHED, detail = "no label text matched the sample list")
}
