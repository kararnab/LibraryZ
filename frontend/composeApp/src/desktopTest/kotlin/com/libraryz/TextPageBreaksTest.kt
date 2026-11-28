package com.libraryz

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import com.libraryz.data.IMAGE_CHAR
import com.libraryz.ui.screens.chunkHeight
import com.libraryz.ui.screens.chunkStarts
import com.libraryz.ui.screens.linesOf
import com.libraryz.ui.screens.measureLines
import com.libraryz.ui.screens.textPageBreaks
import com.libraryz.ui.screens.untrimmed
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Two-page text paginates a measured layout. Table rows are placeholder-only
 * paragraphs with no newline between them, which Skia ends where they
 * start; they must still count as content, so no page runs past its foot
 * (Alice's "List of the Plates" table was clipped mid-row).
 */
class TextPageBreaksTest {
    private val TableRow = ParagraphStyle(
        textAlign = TextAlign.Center,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both, LineHeightStyle.Mode.Fixed),
    )

    @Test
    fun tableRowsStartPagesInsteadOfOverflowingThePreviousOne() {
        val rows = 8
        val text = buildAnnotatedString {
            append("Before the table\n\n")
            // As BookBuilder emits a table: one centred, fixed-height paragraph per row.
            repeat(rows) { withStyle(TableRow) { append(IMAGE_CHAR) } }
            // Then enough text that a page starting with a row fills to its foot.
            repeat(40) { append("\nAfter the table, line $it") }
        }
        val rowStart = text.text.indexOf(IMAGE_CHAR)
        // Rows as tall as BookText makes them, centred like its table rows.
        val placeholders = (0 until rows).map { i ->
            AnnotatedString.Range(Placeholder(200.sp, 60.sp, PlaceholderVerticalAlign.Center), rowStart + i, rowStart + i + 1)
        }
        val measurer = TextMeasurer(createFontFamilyResolver(), Density(1f), LayoutDirection.Ltr)
        val layout = measurer.measure(text, TextStyle(fontSize = 16.sp, lineHeight = 24.sp), placeholders = placeholders, constraints = Constraints(maxWidth = 400))
        // The case that broke: lines Skia reports as empty.
        assertTrue((0 until layout.lineCount).any { layout.getLineStart(it) == layout.getLineEnd(it) }, "no empty-range row lines to test")

        // What's drawn: a row is centred on a fixed-height line, so it reaches
        // above and below the line's box.
        fun rects(line: Int) = layout.placeholderRects.withIndex()
            .filter { (i, r) -> r != null && layout.getLineForOffset(placeholders[i].start) == line }
            .map { it.value!! }
        val drawnTop = { line: Int -> minOf(layout.getLineTop(line), rects(line).minOfOrNull { it.top } ?: Float.MAX_VALUE) }
        val drawnBottom = { line: Int -> maxOf(layout.getLineBottom(line), rects(line).maxOfOrNull { it.bottom } ?: 0f) }
        // Blank lines where a page breaks are skipped, not carried by either page.
        val blank = { line: Int ->
            val end = if (line + 1 < layout.lineCount) layout.getLineStart(line + 1) else text.length
            text.text.substring(layout.getLineStart(line), end).isBlank()
        }
        // Several page heights, so pages start on rows as well as on text.
        for (height in listOf(150f, 170f, 190f, 210f)) {
            val starts = textPageBreaks(layout, height)
            starts.forEachIndexed { p, first ->
                var last = (starts.getOrNull(p + 1) ?: layout.lineCount) - 1
                while (last > first && blank(last)) last--
                val span = drawnBottom(last) - drawnTop(first)
                assertTrue(span <= height || first == last, "page $p spans ${span}px (lines $first..$last), over $height")
            }
        }
    }

    /**
     * A spread lays the book out a chunk at a time (a whole 4 MB EPUB laid out
     * at once ran a 256 MB Android heap out). Chunks end at paragraph ends, so
     * the lines, and the pages cut from them, must be the ones a single
     * layout gives: same starts, same heights, same forced breaks.
     */
    @Test
    fun chunkedLayoutMatchesOneLayout() = runTest {
        val text = buildAnnotatedString {
            repeat(60) { p ->
                append("Paragraph $p. " + "Some words that wrap across the column more than once. ".repeat(1 + p % 4))
                if (p % 9 == 4) {
                    append("\n")
                    // A placeholder-only line, as a block picture is.
                    append(IMAGE_CHAR)
                }
                append("\n")
                if (p % 13 == 0) append("\n")
            }
        }
        val placeholders = text.text.indices.filter { text.text.startsWith(IMAGE_CHAR, it) }
            .map { AnnotatedString.Range(Placeholder(300.sp, 80.sp, PlaceholderVerticalAlign.Center), it, it + 1) }
        val forced = listOf(text.text.indexOf("Paragraph 20"), text.text.indexOf("Paragraph 41"))
        val style = untrimmed(TextStyle(fontSize = 16.sp, lineHeight = 24.sp))
        val measurer = TextMeasurer(createFontFamilyResolver(), Density(1f), LayoutDirection.Ltr)
        fun measure(t: AnnotatedString, ph: List<AnnotatedString.Range<Placeholder>>) =
            measurer.measure(t, style, placeholders = ph, constraints = Constraints(maxWidth = 400))

        val whole = linesOf(measure(text, placeholders), forced)
        for (chunk in listOf(1, 200, 1000)) {
            val chunked = measureLines(text, placeholders, forced, chunkChars = chunk, measure = ::measure)
            assertContentEquals(whole.starts, chunked.starts, "line starts, chunks of $chunk")
            assertContentEquals(whole.forced, chunked.forced, "forced lines, chunks of $chunk")
            assertContentEquals(whole.blank, chunked.blank, "blank lines, chunks of $chunk")
            for (i in 0 until whole.count) {
                assertTrue(abs(whole.tops[i] - chunked.tops[i]) <= 1.5f && abs(whole.bottoms[i] - chunked.bottoms[i]) <= 1.5f,
                    "line $i at ${chunked.tops[i]}..${chunked.bottoms[i]}, not ${whole.tops[i]}..${whole.bottoms[i]} (chunks of $chunk)")
            }
            for (height in listOf(150f, 300f, 700f)) {
                assertContentEquals(whole.pageStarts(height), chunked.pageStarts(height), "pages $height tall, chunks of $chunk")
            }
        }
    }

    /**
     * The scrolling reader stacks one `Text` per chunk; each is only as tall as
     * its own lines, so together they're as tall as one text, and every
     * chunk starts where that text's line does.
     */
    @Test
    fun stackedChunksAreAsTallAsOneText() {
        val text = buildAnnotatedString {
            repeat(30) { p ->
                append("Paragraph $p. " + "Words that wrap across the column. ".repeat(1 + p % 5))
                if (p % 7 == 3) append("\n" + IMAGE_CHAR)
                append("\n")
            }
            append("The last line, with no newline after it.")
        }
        val placeholders = text.text.indices.filter { text.text.startsWith(IMAGE_CHAR, it) }
            .map { AnnotatedString.Range(Placeholder(300.sp, 80.sp, PlaceholderVerticalAlign.Center), it, it + 1) }
        val style = untrimmed(TextStyle(fontSize = 16.sp, lineHeight = 24.sp))
        val measurer = TextMeasurer(createFontFamilyResolver(), Density(1f), LayoutDirection.Ltr)
        fun measure(from: Int, until: Int) = measurer.measure(
            text.subSequence(from, until), style, constraints = Constraints(maxWidth = 400),
            placeholders = placeholders.filter { it.start in from until until }.map { AnnotatedString.Range(it.item, it.start - from, it.end - from) },
        )
        val whole = measure(0, text.length)
        for (size in listOf(1, 150, 600)) {
            val starts = chunkStarts(text.text, size)
            assertTrue(starts.size > 1, "one chunk of $size")
            var y = 0f
            starts.forEachIndexed { i, start ->
                val line = whole.getLineForOffset(start)
                assertTrue(abs(whole.getLineTop(line) - y) <= 1.5f, "chunk $i at $y, its line at ${whole.getLineTop(line)} (chunks of $size)")
                y += chunkHeight(measure(start, starts.getOrNull(i + 1) ?: text.length))
            }
            assertTrue(abs(whole.size.height - y) <= 1.5f, "chunks $y tall, one text ${whole.size.height} (chunks of $size)")
        }
    }
}
