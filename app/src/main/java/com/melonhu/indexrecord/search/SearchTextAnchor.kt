package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.identity

/** A short-lived pointer to one navigation entry. No body, query or offset is persisted. */
internal data class SearchTextAnchor(
    val entry: Long,
    val record: RecordIdentity,
    val terms: List<String>,
    val excerpt: String,
    val semantic: Boolean
)

internal fun SearchResultItem.detailAnchor(entry: Long, terms: List<String>): SearchTextAnchor? {
    val exact = SearchMatchSource.TEXT_EXACT in sources
    if (!exact && SearchMatchSource.TEXT_SEMANTIC !in sources) return null
    val snippet = if (exact) textExactSnippet else textSemanticSnippet
    return SearchTextAnchor(entry, record.identity, terms.filter(String::isNotBlank).take(32),
        snippet.orEmpty().trim().trim('…').trim().take(240), !exact)
}

/** All ranges are UTF-16 offsets in the displayed text. Never insert markup or mutate the source. */
internal fun searchHighlightRanges(text: String, terms: List<String>): List<IntRange> {
    if (text.isEmpty()) return emptyList()
    val ranges = ArrayList<IntRange>()
    for (term in terms) {
        if (term.isBlank()) continue
        var start = 0
        while (start < text.length && ranges.size < 512) {
            val index = text.indexOf(term, start, ignoreCase = true)
            if (index < 0) break
            start = index + term.length
            ranges.add(index until start)
        }
    }
    if (ranges.size < 2) return ranges
    ranges.sortBy { it.first }
    val merged = ArrayList<IntRange>()
    for (range in ranges) {
        val last = merged.lastOrNull()
        if (last == null || range.first > last.last + 1) merged.add(range)
        else if (range.last > last.last) merged[merged.lastIndex] = last.first..range.last
    }
    return merged
}

internal data class SearchTextMatch(val ranges: List<IntRange>, val focus: Int, val score: Int)

/** Select the paragraph containing the actual snippet when a word occurs more than once.
 * NAS plain text, HTML and the Markdown renderer can disagree on line/space boundaries.
 * Match only visible characters and map the resulting positions back to the original span. */
internal fun SearchTextAnchor.match(text: String): SearchTextMatch? {
    if (text.isBlank()) return null
    val termsFound = searchHighlightRanges(text, terms)
    if (termsFound.isEmpty() && !semantic) return null
    val needle = excerpt.filterNot(Char::isWhitespace)
    if (needle.isNotEmpty()) {
        val compact = text.filterNot(Char::isWhitespace)
        val start = compact.indexOf(needle, ignoreCase = true)
        val range = when {
            start >= 0 -> start until start + needle.length
            compact.length >= 8 && needle.contains(compact, ignoreCase = true) -> compact.indices
            else -> {
                // An excerpt straddling paragraphs still contains verbatim runs from the original.
                // Requiring a substantial run keeps unrelated, short tokens from winning.
                val run = minOf(20, needle.length, compact.length)
                if (run < 12) null else (0..needle.length - run step 6).firstNotNullOfOrNull { offset ->
                    val index = compact.indexOf(needle.substring(offset, offset + run), ignoreCase = true)
                    if (index == -1) null else index until index + run
                }
            }
        }
        if (range != null) {
            var cursor = -1
            var first = 0
            var last = 0
            for (i in text.indices) {
                if (text[i].isWhitespace()) continue
                cursor++
                if (cursor == range.first) first = i
                if (cursor == range.last) { last = i; break }
            }
            val match = termsFound.firstOrNull { it.last >= first && it.first <= last }
            if (match != null || semantic) {
                return SearchTextMatch(
                    if (match == null) listOf(first..last) else termsFound,
                    match?.first ?: first, 1000 + if (start >= 0) 500 else range.last - range.first
                )
            }
        }
    }
    // A semantic preview can refer to a different revision. Do not invent a location for it.
    if (termsFound.isEmpty() || (semantic && needle.isNotEmpty())) return null
    return SearchTextMatch(termsFound, termsFound.first().first, terms.count { text.contains(it, true) })
}
