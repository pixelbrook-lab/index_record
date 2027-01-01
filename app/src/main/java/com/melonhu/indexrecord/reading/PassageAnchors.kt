package com.melonhu.indexrecord.reading

/** The same quote may be wrapped into different text runs on phone and desktop.
 * Compare visible text without layout whitespace, then map back to measured offsets.
 * A stale ordinal alone must not resolve two otherwise equivalent quotations. */
internal object PassageAnchors {
    data class Spot(val index: Int, val offset: Int)
    data class Part(val index: Int, val offset: Int, val quote: String)

    private fun Char.omitted() = isWhitespace() || this == '\u200B' || this == '\uFFFC'
    private fun String.compact() = filterNot { it.omitted() }
    private fun String.floorOffset(offset: Int) = offset.coerceIn(0, length).let {
        if (it in 1 until length && this[it].isLowSurrogate() && this[it - 1].isHighSurrogate()) it - 1 else it
    }

    fun parts(text: List<String>): List<Part> = buildList {
        for ((i, s) in text.withIndex()) {
            var offset = 0
            while (offset < s.length) {
                val end = s.floorOffset(offset + 600)
                val stop = if (end == s.length) end else {
                    val at = s.lastIndexOfAny(charArrayOf('\n','。','！','？','.'),end - 1)
                    if (at >= offset + 240) at + 1 else end
                }
                val piece = s.substring(offset,stop)
                val first = piece.indexOfFirst { !it.omitted() }
                if (first >= 0) add(Part(i,offset + first,piece.substring(first).trimEnd()))
                offset = stop
            }
        }
    }

    fun save(key: ShelfKey, slot: String, text: List<String>, index: Int, at: Int,
             limit: Int, title: String, captureTime: Long, note: String = ""): Passage? {
        val body = text.getOrNull(index) ?: return null
        val start = body.floorOffset(at)
        val end = body.floorOffset(start + limit.coerceIn(0,1600))
        val quote = body.substring(start,end).trim()
        if (quote.compact().isBlank()) return null
        val left = (text.getOrNull(index-1).orEmpty().takeLast(90)+body.substring(maxOf(0,start-90),start))
        val right = body.substring(end,minOf(end+90,body.length))+text.getOrNull(index+1).orEmpty().take(90)
        return Passage(key, slot, index, quote, left.takeLast(90).trimStart { it.isLowSurrogate() },
            right.take(90).trimEnd { it.isHighSurrogate() }, title.take(300).trimEnd { it.isHighSurrogate() },
            captureTime.coerceIn(0L,253402300799999L), note.take(512).trimEnd { it.isHighSurrogate() })
    }

    fun resolve(text: List<String>, anchor: Passage): Spot? {
        val needle = anchor.quote.compact()
        if (needle.isBlank()) return null
        val before = anchor.before.compact().takeLast(72)
        val after = anchor.after.compact().take(72)
        val starts = IntArray(text.size)
        val merged = buildString {
            for ((index, s) in text.withIndex()) {
                starts[index] = length
                s.forEach { if (!it.omitted()) append(it) }
            }
        }
        var best = -1
        var bestScore = -1
        var second = -1
        var at = merged.indexOf(needle)
        while (at >= 0) {
            val end = at + needle.length
            val score = merged.substring(maxOf(0,at-before.length),at).commonSuffixWith(before).length +
                merged.substring(end,minOf(merged.length,end+after.length)).commonPrefixWith(after).length
            if (score > bestScore) {
                second = bestScore
                best = at
                bestScore = score
            } else second = maxOf(second,score)
            at = merged.indexOf(needle,at+1)
        }
        if (best < 0 || (second >= 0 && bestScore-second < 3)) return null
        val block = starts.indexOfLast { it <= best }
        if (block < 0) return null
        var remaining = best-starts[block]
        for ((i,ch) in text[block].withIndex()) {
            if (!ch.omitted() && remaining-- == 0) return Spot(block,i)
        }
        return null
    }
}
