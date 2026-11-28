package com.libraryz.ui.screens

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import com.libraryz.data.pageBreaks
import kotlinx.coroutines.yield

/**
 * Where each line of a book's text sits, laid out for one column width and
 * style: enough to cut it into pages of any height without laying it out
 * again. Kept instead of the layout itself, which for a whole book runs to
 * hundreds of megabytes (a 4 MB EPUB ran a 256 MB Android heap out).
 *
 * Per line: its first character's offset in the text ([starts], ascending),
 * the highest and lowest edges it draws ([tops], [bottoms]; a table row
 * centred on its line reaches past the line's box), whether it's only
 * whitespace ([blank]) and whether a page must start with it ([forced]).
 */
internal class TextLines(
    val starts: IntArray,
    val tops: FloatArray,
    val bottoms: FloatArray,
    val blank: BooleanArray,
    val forced: BooleanArray,
) {
    val count: Int get() = starts.size

    /** The first line of each [height]-tall page. */
    fun pageLines(height: Float): List<Int> =
        pageBreaks(count, { tops[it] }, { bottoms[it] }, height, { blank[it] }, { forced[it] })

    /** The text offset each [height]-tall page starts at. */
    fun pageStarts(height: Float): IntArray = pageLines(height).map { starts[it] }.toIntArray()

    /** The line holding [offset]. */
    fun lineAt(offset: Int): Int = starts.lastAtMost(offset)
}

/** The index of the last element at most [value] in this ascending array; 0 when there's none. */
internal fun IntArray.lastAtMost(value: Int): Int {
    var lo = 0
    var hi = size - 1
    var found = 0
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (this[mid] <= value) {
            found = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return found
}

/**
 * [style] for [measureLines]: a layout trims the space above its first line
 * and below its last, which chunks would do at every chunk's edges. Without
 * the trim every line keeps its full height, as one layout's inner lines do.
 */
internal fun untrimmed(style: TextStyle): TextStyle =
    style.copy(lineHeightStyle = (style.lineHeightStyle ?: LineHeightStyle.Default).copy(trim = LineHeightStyle.Trim.None))

/** About how much text is laid out at a time; a chunk always ends at a paragraph's end. */
internal const val CHUNK_CHARS = 16_000

/**
 * [text] laid out a chunk at a time by [measure] (the column width and style
 * are its business), keeping only each line's place ([TextLines]). Chunks
 * end at a newline, and lines never break across paragraphs, so the lines
 * are the ones one layout of the whole text would have; each chunk sits
 * below the one before. Yields between chunks, so it can be cancelled, and
 * on a single-threaded platform (Wasm) the page stays responsive.
 * [placeholders] are [text]'s, sorted; [pageStarts], offsets a page must
 * start at. [measure] lays out in an [untrimmed] style.
 */
internal suspend fun measureLines(
    text: AnnotatedString,
    placeholders: List<AnnotatedString.Range<Placeholder>>,
    pageStarts: List<Int>,
    chunkChars: Int = CHUNK_CHARS,
    measure: (AnnotatedString, List<AnnotatedString.Range<Placeholder>>) -> TextLayoutResult,
): TextLines {
    val lines = LinesBuilder()
    var from = 0
    var y = 0f
    var p = 0
    while (from < text.length) {
        yield()
        val until = chunkEnd(text.text, from, chunkChars)
        val first = p
        while (p < placeholders.size && placeholders[p].start < until) p++
        val local = placeholders.subList(first, p).map { AnnotatedString.Range(it.item, it.start - from, it.end - from) }
        y = lines.add(measure(text.subSequence(from, until), local), from, y, last = until >= text.length)
        from = until
    }
    return lines.build(pageStarts.filter { it < text.length })
}

/** All of one [layout] (the whole text): what [measureLines] keeps, for tests and short texts. */
internal fun linesOf(layout: TextLayoutResult, pageStarts: List<Int> = emptyList()): TextLines {
    val lines = LinesBuilder()
    lines.add(layout, 0, 0f, last = true)
    return lines.build(pageStarts.filter { it < layout.layoutInput.text.length })
}

/**
 * Where [text]'s chunks of about [chunkChars] start, each at a paragraph's
 * start (see [measureLines]); empty for empty text. The scrolling reader
 * shows one chunk per list item, so only those on screen are laid out.
 */
internal fun chunkStarts(text: String, chunkChars: Int): IntArray {
    val starts = ArrayList<Int>()
    var from = 0
    while (from < text.length) {
        starts += from
        from = chunkEnd(text, from, chunkChars)
    }
    return starts.toIntArray()
}

/**
 * How tall [layout] of a chunk draws, leaving out the empty line a chunk
 * ending in a newline gets after it (see [measureLines]): the next chunk's
 * first line takes its place.
 */
internal fun chunkHeight(layout: TextLayoutResult): Float {
    val text = layout.layoutInput.text.text
    val count = layout.lineCount
    if (count < 2 || !text.endsWith('\n') || layout.getLineStart(count - 1) < text.length - 1) return layout.size.height.toFloat()
    val kept = count - 1
    var bottom = layout.getLineBottom(kept - 1)
    layout.layoutInput.placeholders.forEachIndexed { i, range ->
        val rect = layout.placeholderRects.getOrNull(i) ?: return@forEachIndexed
        if (layout.getLineForOffset(range.start) < kept) bottom = maxOf(bottom, rect.bottom)
    }
    return bottom
}

/** Where a chunk starting at [from] ends: just past the first newline [chunkChars] on, or the text's end. */
private fun chunkEnd(text: String, from: Int, chunkChars: Int): Int {
    if (text.length - from <= chunkChars) return text.length
    val newline = text.indexOf('\n', from + chunkChars)
    return if (newline < 0) text.length else newline + 1
}

private class LinesBuilder {
    private var starts = IntArray(1024)
    private var tops = FloatArray(1024)
    private var bottoms = FloatArray(1024)
    private var blank = BooleanArray(1024)
    private var n = 0

    /**
     * [layout]'s lines, its text starting at [from] in the book's and its top
     * at [y]. Returns where the next chunk's top goes. Placeholder lines need
     * two corrections, or they're cut off at the foot of a page:
     * - A line spans what its placeholders draw, which can reach above and
     *   below its box: table rows are centred on fixed-height lines.
     * - A line's text runs to where the next line starts: Skia ends a line of
     *   only a placeholder where it starts, and read as empty those lines
     *   looked blank, so they were skipped at the top of a page.
     */
    fun add(layout: TextLayoutResult, from: Int, y: Float, last: Boolean): Float {
        val text = layout.layoutInput.text.text
        var count = layout.lineCount
        // A text ending in a newline gets an empty line after it, where the next chunk's first line
        // goes. (Skia starts it at the newline, not after it.) Laying the chunk out without the
        // newline instead won't do: a paragraph of only a picture then doesn't grow to its height.
        if (!last && count > 1 && text.endsWith('\n') && layout.getLineStart(count - 1) >= text.length - 1) count--
        if (count == 0) return y
        val drawnTop = HashMap<Int, Float>()
        val drawnBottom = HashMap<Int, Float>()
        layout.layoutInput.placeholders.forEachIndexed { i, range ->
            val rect = layout.placeholderRects.getOrNull(i) ?: return@forEachIndexed
            val line = layout.getLineForOffset(range.start)
            drawnTop[line] = minOf(drawnTop[line] ?: rect.top, rect.top)
            drawnBottom[line] = maxOf(drawnBottom[line] ?: rect.bottom, rect.bottom)
        }
        for (line in 0 until count) {
            grow()
            val start = layout.getLineStart(line)
            val end = if (line + 1 < count) layout.getLineStart(line + 1) else text.length
            starts[n] = from + start
            tops[n] = y + minOf(layout.getLineTop(line), drawnTop[line] ?: Float.MAX_VALUE)
            bottoms[n] = y + maxOf(layout.getLineBottom(line), drawnBottom[line] ?: 0f)
            blank[n] = (start until end).all { text[it].isWhitespace() }
            n++
        }
        return y + layout.getLineBottom(count - 1)
    }

    private fun grow() {
        if (n < starts.size) return
        val size = starts.size * 2
        starts = starts.copyOf(size)
        tops = tops.copyOf(size)
        bottoms = bottoms.copyOf(size)
        blank = blank.copyOf(size)
    }

    fun build(pageStarts: List<Int>): TextLines {
        val lines = TextLines(starts.copyOf(n), tops.copyOf(n), bottoms.copyOf(n), blank.copyOf(n), BooleanArray(n))
        if (n > 0) for (offset in pageStarts) lines.forced[lines.lineAt(offset)] = true
        return lines
    }
}
