package com.libraryz.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.key
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import com.libraryz.data.PageLayout
import com.libraryz.data.Spreads
import com.libraryz.data.TEXT_POSITIONS
import com.libraryz.data.TextReader
import com.libraryz.data.authorsShort
import com.libraryz.data.pagesLeftLabel
import com.libraryz.theme.LibraryZ
import com.libraryz.theme.LocalReduceMotion
import com.libraryz.theme.Motion
import com.libraryz.theme.dissolveFrom
import com.libraryz.theme.movementSpec
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.graphics.TransformOrigin
import com.libraryz.ui.components.bookBoxes
import com.libraryz.ui.components.pageText
import com.libraryz.ui.components.prefetchImages
import com.libraryz.ui.components.SizedText
import com.libraryz.ui.components.prepare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.AnnotatedString
import com.libraryz.theme.ReadingTheme
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlin.math.ceil
import kotlin.math.abs
import kotlin.math.roundToInt

/** Why a two-page text spread changed, which decides how it animates. */
private enum class SpreadChange { Forward, Back, Jump, Repage }

/* ---------------- Flowing text ---------------- */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TextReaderLayout(
    reader: TextReader,
    title: String,
    authors: String?,
    wide: Boolean,
    prefs: ReaderPrefs,
    onPrefsChange: (ReaderPrefs) -> Unit,
    settingsOpen: Boolean,
    onSettingsOpen: (Boolean) -> Unit,
    scroll: LazyListState,
    startPosition: Int,
    percent: Int,
    onPosition: (Int) -> Unit,
    chrome: Boolean,
    onToggleChrome: () -> Unit,
    onClose: () -> Unit,
    end: @Composable () -> Unit,
    spread: Boolean,
    layout: PageLayout,
    onLayoutChange: (PageLayout) -> Unit,
    pager: TextPager,
) {
    val theme = prefs.theme
    var contentsOpen by remember { mutableStateOf(false) }
    val settings = @Composable {
        ReadingSettings(
            prefs, onPrefsChange,
            showWidth = wide,
            layout = layout.takeIf { wide },
            onLayoutChange = onLayoutChange,
            spread = spread,
            showBookFonts = reader.hasBookFonts,
            showTables = reader.tables.isNotEmpty(),
            showOverrides = reader.styled,
        )
    }
    val reduce = LocalReduceMotion.current
    Box(Modifier.fillMaxSize().background(theme.background)) {
        Row(Modifier.fillMaxSize()) {
            // The bars only fade: sliding them would re-page the book every frame.
            val topBar: @Composable (Modifier) -> Unit = { modifier ->
                Row(
                    modifier = modifier.fillMaxWidth().height(if (wide) 64.dp else 56.dp)
                        .padding(horizontal = if (wide) 12.dp else 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Close reader", tint = theme.muted)
                    }
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Text(title, style = MaterialTheme.typography.labelLarge, color = theme.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val byline = authorsShort(authors)
                        if (wide && byline.isNotEmpty()) {
                            Text(byline, style = MaterialTheme.typography.bodySmall, color = theme.muted, maxLines = 1)
                        }
                    }
                    if (reader.chapters.size >= 2) {
                        IconButton(onClick = { contentsOpen = true }) {
                            Icon(Icons.AutoMirrored.Rounded.List, contentDescription = "Contents", tint = theme.muted)
                        }
                    }
                    IconButton(onClick = { onSettingsOpen(!settingsOpen) }) {
                        Box(
                            Modifier.size(40.dp).clip(CircleShape)
                                .background(if (wide && settingsOpen) theme.rule else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.TextFields, contentDescription = "Reading settings", tint = theme.muted)
                        }
                    }
                    FullscreenButton(theme.muted)
                }
            }
            // A new reading theme dissolves in over the old one.
            Column(
                Modifier.weight(1f).fillMaxHeight().dissolveFrom(theme.background)
                    .then(if (spread) Modifier.statusBarsPadding() else Modifier),
            ) {
                AnimatedVisibility(chrome && !spread, enter = fadeIn(Motion.standard(Motion.MEDIUM)), exit = fadeOut(Motion.standard())) {
                    topBar(Modifier.statusBarsPadding())
                }
                // Thin full-width progress line.
                Box(Modifier.fillMaxWidth().height(2.dp).background(theme.rule)) {
                    Box(Modifier.fillMaxWidth(percent / 100f).fillMaxHeight().background(theme.muted))
                }
                if (spread) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        TextSpreadView(
                            reader = reader,
                            title = title,
                            prefs = prefs,
                            startPosition = startPosition,
                            percent = percent,
                            onPosition = onPosition,
                            pager = pager,
                            chrome = chrome,
                            onToggleChrome = onToggleChrome,
                            end = end,
                        )
                        // Over the running heads, not above the pages: showing it mustn't
                        // change their height, which would lay the whole book out again.
                        // Box's own overload, not the enclosing Column's.
                        androidx.compose.animation.AnimatedVisibility(chrome, enter = fadeIn(Motion.standard(Motion.MEDIUM)), exit = fadeOut(Motion.standard())) {
                            topBar(Modifier.background(theme.background))
                        }
                    }
                } else {
                    // A tap on the text shows or hides the bars (buttons in it, like
                    // the end card's, take their own taps first).
                    Box(Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) { detectTapGestures { onToggleChrome() } }) {
                        TextView(
                            reader = reader,
                            pager = pager,
                            scroll = scroll,
                            prefs = prefs,
                            wide = wide,
                            startPosition = startPosition,
                            onPosition = onPosition,
                            end = end,
                        )
                    }
                }
                // Pages carry their own feet in a spread.
                AnimatedVisibility(chrome && !spread, enter = fadeIn(Motion.standard(Motion.MEDIUM)), exit = fadeOut(Motion.standard())) {
                Row(
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().height(if (wide) 48.dp else 44.dp)
                        .padding(horizontal = if (wide) 32.dp else 28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        authorsShort(authors),
                        style = MaterialTheme.typography.bodySmall,
                        color = theme.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (wide) "← → to turn · $percent%" else "$percent%",
                        style = MaterialTheme.typography.bodySmall,
                        color = theme.muted,
                    )
                }
                }
            }
            // In two pages the panel floats, so opening it doesn't re-page the book.
            AnimatedVisibility(
                wide && settingsOpen && !spread,
                enter = fadeIn(Motion.standard(Motion.MEDIUM)) + if (reduce) EnterTransition.None else slideInHorizontally(movementSpec()) { it / 3 },
                exit = fadeOut(Motion.standard()) + if (reduce) ExitTransition.None else slideOutHorizontally(movementSpec()) { it / 3 },
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.width(340.dp).fillMaxHeight(),
                ) {
                    Column(
                        Modifier.statusBarsPadding().verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Reading settings", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                            IconButton(onClick = { onSettingsOpen(false) }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Close settings")
                            }
                        }
                        settings()
                    }
                }
            }
        }
        // The floating panel grows out of the settings button's corner.
        val fromCorner = TransformOrigin(1f, 0f)
        AnimatedVisibility(
            wide && settingsOpen && spread,
            enter = fadeIn(Motion.standard(Motion.MEDIUM)) +
                if (reduce) EnterTransition.None else scaleIn(movementSpec(), initialScale = 0.9f, transformOrigin = fromCorner),
            exit = fadeOut(Motion.standard()) +
                if (reduce) ExitTransition.None else scaleOut(movementSpec(), targetScale = 0.9f, transformOrigin = fromCorner),
            modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 64.dp, end = 64.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 6.dp,
                modifier = Modifier.width(360.dp),
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Reading settings", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        IconButton(onClick = { onSettingsOpen(false) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close settings")
                        }
                    }
                    settings()
                }
            }
        }
    }
    if (contentsOpen) {
        val here = pager.offset() ?: (startPosition.toFloat() / (TEXT_POSITIONS - 1) * reader.text.length).roundToInt()
        ContentsSheet(
            chapters = reader.chapters,
            current = reader.chapters.indexOfLast { it.offset <= here },
            onPick = { pager.goTo(it.offset); contentsOpen = false },
            onDismiss = { contentsOpen = false },
        )
    }
    if (!wide && settingsOpen) {
        ModalBottomSheet(
            onDismissRequest = { onSettingsOpen(false) },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(
                Modifier.padding(start = 24.dp, end = 24.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Text("Reading settings", style = MaterialTheme.typography.titleMedium)
                settings()
            }
        }
    }
}

/** How much text one item of the scrolling reader holds: a few screens. */
private const val SCROLL_CHUNK_CHARS = 4_000

/**
 * Flowing text in a readable measure, followed by the end card. The text is
 * a lazy list of paragraph-aligned chunks ([chunkStarts]), so only what's on
 * screen is laid out: one `Text` of a whole book ran a phone's heap out.
 * Position is the character offset at the top of the screen, as one of
 * [TEXT_POSITIONS], as in two pages; it's restored on open and whenever the
 * text is re-sized (size, spacing, width), and the bottom reads as the end.
 */
@Composable
private fun TextView(
    reader: TextReader,
    pager: TextPager,
    scroll: LazyListState,
    prefs: ReaderPrefs,
    wide: Boolean,
    startPosition: Int,
    onPosition: (Int) -> Unit,
    end: @Composable () -> Unit,
) {
    val last = TEXT_POSITIONS - 1
    val length = reader.text.length
    val chunks = remember(reader) { chunkStarts(reader.text.text, SCROLL_CHUNK_CHARS) }
    fun chunkOf(offset: Int): Int = chunks.lastAtMost(offset)
    // Each chunk's current layout, by item: where offsets are on screen.
    val layouts = remember(reader) { mutableStateMapOf<Int, TextLayoutResult>() }
    // A pending scroll to a character offset: the start, or where the reader
    // was when the text was re-sized.
    var restore by remember(reader) {
        mutableStateOf<Int?>((startPosition.toFloat() / last * length).roundToInt().coerceIn(0, length))
    }
    val topPadding = if (wide) 56.dp else 28.dp
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // The offset [below] px under the top of the screen; the text's length on the end card.
    fun offsetAt(below: Float = 0f): Int {
        val item = scroll.firstVisibleItemIndex
        if (item >= chunks.size) return length
        val y = scroll.firstVisibleItemScrollOffset + below
        val l = layouts[item] ?: return chunks[item]
        return chunks[item] + l.getLineStart(l.getLineForVerticalPosition(y.coerceAtLeast(0f)))
    }
    // Puts [offset]'s line [margin] px below the top of the screen.
    suspend fun scrollTo(offset: Int, margin: Float) {
        if (offset >= length || chunks.isEmpty()) {
            scroll.scrollToItem(chunks.size)
            return
        }
        val item = chunkOf(offset)
        scroll.scrollToItem(item)
        val l = snapshotFlow { layouts[item] }.filterNotNull().first()
        val top = l.getLineTop(l.getLineForOffset(offset - chunks[item]))
        scroll.scrollToItem(item, top.roundToInt())
        if (margin > 0f) scroll.scrollBy(-margin)
    }

    SideEffect {
        pager.goTo = { offset ->
            // A little space above, so a heading doesn't sit against the bar.
            val margin = with(density) { 16.dp.toPx() }
            scope.launch { scrollTo(offset.coerceIn(0, length), margin) }
        }
        // Just below the top: a jump leaves a margin above its heading.
        pager.offset = { offsetAt(with(density) { 24.dp.toPx() }) }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gutter = if (wide) 40.dp else 28.dp
        val style = LocalTextStyle.current.merge(
            TextStyle(
                fontFamily = LibraryZ.tokens.serif,
                fontSize = prefs.textSize.sp,
                lineHeight = (prefs.textSize * prefs.spacing.factor).sp,
                color = prefs.theme.ink,
                textAlign = if (reader.styled) prefs.overrides.baseAlign(TextAlign.Unspecified) else TextAlign.Unspecified,
            ),
        )
        val columnWidth = min(maxWidth, prefs.width.max) - gutter * 2
        val pictureHeight = maxHeight * 0.85f
        val measurer = rememberTextMeasurer(cacheSize = 0)
        // Pictures and tables fit the column, pictures most of the screen's height. Sized
        // off the main thread; until a new sizing is ready the last one stays up.
        val sizedState = produceState<SizedText?>(null, reader, columnWidth, pictureHeight, density, style, prefs.theme, prefs.bookFonts, prefs.fixedTables, prefs.overrides) {
            value = withContext(Dispatchers.Default) {
                prepare(reader, columnWidth, pictureHeight, style, prefs.theme, density, measurer, prefs.bookFonts, prefs.fixedTables, prefs.overrides)
            }
        }
        val sized = sizedState.value
        if (sized == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = prefs.theme.muted) }
            return@BoxWithConstraints
        }
        // Re-sized: keep the reader at the same words, not the same pixels.
        var shown by remember(reader) { mutableStateOf<SizedText?>(null) }
        if (sized !== shown) {
            if (shown != null && restore == null) restore = offsetAt()
            layouts.clear()
            shown = sized
        }
        LaunchedEffect(restore, sized) {
            val offset = restore ?: return@LaunchedEffect
            scrollTo(offset, 0f)
            restore = null
        }
        LaunchedEffect(reader) {
            snapshotFlow {
                if (restore != null) null else Triple(scroll.firstVisibleItemIndex, scroll.firstVisibleItemScrollOffset, scroll.canScrollForward)
            }.collect { state ->
                val (_, _, more) = state ?: return@collect
                // At the bottom (or text shorter than the screen) the book has been read.
                onPosition(if (!more) last else (offsetAt().toFloat() / length.coerceAtLeast(1) * last).roundToInt())
            }
        }
        val emPx = with(density) { prefs.textSize.sp.toPx() }
        // Unclipped: the chunks sit one under the next as one text would.
        val chunkStyle = untrimmed(style.merge(TextStyle(lineHeightStyle = sized.lineHeightStyle)))
        LazyColumn(
            state = scroll,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = topPadding, bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items(chunks.size) { i ->
                val start = chunks[i]
                val until = if (i + 1 < chunks.size) chunks[i + 1] else length
                ChunkText(
                    text = remember(sized, i) { sized.text.subSequence(start, until) },
                    start = start,
                    style = chunkStyle,
                    inlineContent = sized.inlineContent,
                    reader = reader,
                    emPx = emPx,
                    theme = prefs.theme,
                    onLayout = { layouts[i] = it },
                    // The whole column even when the text is short, so headings center in it.
                    modifier = Modifier.fillMaxWidth().widthIn(max = prefs.width.max).padding(horizontal = gutter),
                )
            }
            item {
                Box(Modifier.fillMaxWidth().widthIn(max = prefs.width.max).padding(start = gutter, end = gutter, top = 40.dp)) { end() }
            }
        }
    }
}

/**
 * One chunk of the scrolling reader, [start] being where it begins in the
 * book: only as tall as its own lines ([chunkHeight]), its boxes drawn.
 */
@Composable
private fun ChunkText(
    text: AnnotatedString,
    start: Int,
    style: TextStyle,
    inlineContent: Map<String, InlineTextContent>,
    reader: TextReader,
    emPx: Float,
    theme: ReadingTheme,
    onLayout: (TextLayoutResult) -> Unit,
    modifier: Modifier = Modifier,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    // Read while measuring, so not state: the text's layout is ready once it's measured.
    val measured = remember { arrayOfNulls<TextLayoutResult>(1) }
    Text(
        text = text,
        style = style,
        inlineContent = inlineContent,
        onTextLayout = {
            measured[0] = it
            layout = it
            onLayout(it)
        },
        modifier = modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val height = measured[0]?.let { ceil(chunkHeight(it)).toInt() }?.coerceAtMost(placeable.height) ?: placeable.height
                layout(placeable.width, height) { placeable.place(0, 0) }
            }
            // Its own width, not its longest line's: rules and boxes span the column.
            .bookBoxes(reader, start, { layout }, emPx, theme),
    )
}

/** The first line of each [height]-tall page of [layout] (see [TextLines]). */
internal fun textPageBreaks(layout: TextLayoutResult, height: Float, pageStarts: List<Int> = emptyList()): List<Int> =
    linesOf(layout, pageStarts).pageLines(height)

/** A book's text sized for a spread's column, in [style], and where its lines fall in a column [columnPx] wide. */
private class LaidText(val sized: SizedText, val style: TextStyle, val lines: TextLines, val columnPx: Int)

/** A spread's right-hand slot left blank, so the next document starts on the left. */
private const val BLANK_PAGE = -1

/**
 * Lets the reader's key handler turn a two-page text spread, which keeps its
 * pages to itself. [TextSpreadView] fills these in while it's shown.
 */
class TextPager {
    var turn: (Int) -> Unit = {}
    /** To the first spread, or ([toEnd]) the last. */
    var jump: (toEnd: Boolean) -> Unit = {}
    /** To a character offset in the text, e.g. a chapter picked from the contents. */
    var goTo: (offset: Int) -> Unit = {}
    /**
     * Where the reader is, as a character offset: the last one shown in a
     * spread (so a chapter starting on the right-hand page counts, as in the
     * running head), else near the top of the screen. Null before layout.
     */
    var offset: () -> Int? = { null }
}

/**
 * Flowing text as a printed book's two-page spread: paginated, never
 * scrolled. Running heads carry the book title (left) and the chapter
 * (right); the feet, book % and the pages left in the chapter. Tap or click
 * the outer fifth of either side, swipe, or use the keys (via [pager]) to
 * turn; the middle shows and hides the bars. Pages are measured for the
 * current size and font, so they aren't stable page numbers; position stays
 * the per-mille of [TEXT_POSITIONS] that scrolling uses.
 */
@Composable
private fun TextSpreadView(
    reader: TextReader,
    title: String,
    prefs: ReaderPrefs,
    startPosition: Int,
    percent: Int,
    onPosition: (Int) -> Unit,
    pager: TextPager,
    chrome: Boolean,
    onToggleChrome: () -> Unit,
    end: @Composable () -> Unit,
) {
    val theme = prefs.theme
    val last = TEXT_POSITIONS - 1
    val chapters = reader.chapters
    // Where the reader is, as a character offset: stays put when the pages
    // are re-measured (text size, spacing, window size). Past the text = the end card.
    var anchor by remember(reader) {
        mutableStateOf((startPosition.toFloat() / last * reader.text.length).roundToInt().coerceIn(0, reader.text.length))
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val column = textColumnWidth(maxWidth)
        // Running head (16 + 20) and foot (14 + 16) around the body; page padding 28 / 20.
        val pageHeight = maxHeight
        val bodyHeight = maxHeight - 28.dp - 20.dp - 36.dp - 30.dp
        val baseStyle = TextStyle(
            fontFamily = LibraryZ.tokens.serif,
            fontSize = prefs.textSize.sp,
            lineHeight = (prefs.textSize * prefs.spacing.factor).sp,
            color = theme.ink,
            textAlign = if (reader.styled) prefs.overrides.baseAlign(TextAlign.Justify) else TextAlign.Justify,
        )
        val emPx = with(density) { prefs.textSize.sp.toPx() }
        val measurer = rememberTextMeasurer(cacheSize = 0)
        val columnPx = with(density) { column.roundToPx() }.coerceAtLeast(1)
        val bodyPx = with(density) { bodyHeight.toPx() }.coerceAtLeast(1f)
        // Size the text and lay it out off the main thread, a chunk at a time,
        // keeping only where each line sits; pages are cut from that, and each
        // draws only its own text. Until a new layout is ready the last one
        // stays up, with the text and style it was measured in.
        val laid by produceState<LaidText?>(null, reader, column, bodyHeight, density, baseStyle, theme, prefs.bookFonts, prefs.fixedTables, prefs.overrides) {
            value = withContext(Dispatchers.Default) {
                // A picture or table row fits a page, a little under so rounding can't push it over.
                val sized = prepare(reader, column, bodyHeight - 2.dp, baseStyle, theme, density, measurer, prefs.bookFonts, prefs.fixedTables, prefs.overrides)
                val style = baseStyle.copy(lineHeightStyle = sized.lineHeightStyle)
                val measured = untrimmed(style)
                val lines = measureLines(sized.text, sized.placeholders, reader.pageStarts) { chunk, placeholders ->
                    measurer.measure(chunk, measured, placeholders = placeholders, constraints = Constraints(maxWidth = columnPx))
                }
                LaidText(sized, style, lines, columnPx)
            }
        }
        val current = laid
        if (current == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = theme.muted) }
            SideEffect {
                pager.turn = {}
                pager.jump = { toEnd -> anchor = if (toEnd) reader.text.length else 0 }
                pager.goTo = { offset -> anchor = offset.coerceIn(0, reader.text.length) }
                pager.offset = { null }
            }
            return@BoxWithConstraints
        }
        val sized = current.sized
        val text = sized.text
        val style = current.style
        val lines = current.lines
        val starts = remember(lines, bodyPx) { lines.pageStarts(bodyPx) }
        val pageCount = starts.size
        fun startOf(p: Int): Int = if (p >= pageCount) text.length else starts[p]
        fun endOf(p: Int): Int = if (p + 1 >= pageCount) text.length else startOf(p + 1)
        fun pageAt(offset: Int): Int {
            if (pageCount == 0 || offset >= text.length) return pageCount
            return starts.lastAtMost(offset)
        }
        // Two pages a spread, the end card in the slot after the last page.
        // Each of the book's documents starts a spread, on the left.
        val leftStarts = remember(starts) { reader.spreadStarts.filter { it < text.length }.mapTo(HashSet()) { pageAt(it) } }
        val spreads = remember(pageCount, leftStarts) { Spreads(pageCount, coverAlone = false, leftStarts = leftStarts) }
        // Empty text: straight to the end card.
        val slots = spreads.at(pageAt(anchor)).ifEmpty { listOf(pageCount) }
        val atEnd = pageCount in slots
        // How the next change of spread came about: a turn slides that way,
        // a jump fades, and re-paging (size, font, window) just swaps.
        var change by remember { mutableStateOf(SpreadChange.Repage) }
        LaunchedEffect(slots) { change = SpreadChange.Repage }

        SideEffect {
            pager.turn = { delta ->
                change = if (delta > 0) SpreadChange.Forward else SpreadChange.Back
                anchor = startOf(spreads.turn(pageAt(anchor), delta))
            }
            pager.jump = { toEnd ->
                change = SpreadChange.Jump
                anchor = if (toEnd) text.length else 0
            }
            pager.goTo = { offset ->
                change = SpreadChange.Jump
                anchor = offset.coerceIn(0, text.length)
            }
            pager.offset = { (endOf(slots.filter { it < pageCount }.maxOrNull() ?: pageCount) - 1).coerceAtLeast(0) }
        }
        LaunchedEffect(slots, atEnd) {
            onPosition(if (atEnd) last else (startOf(slots.first()).toFloat() / text.length.coerceAtLeast(1) * last).roundToInt())
        }
        // The next spread's pictures, decoded while this one is read.
        LaunchedEffect(slots, starts) {
            val next = spreads.at(spreads.turn(slots.first(), 1)).filter { it < pageCount }
            if (next.isNotEmpty() && next != slots) prefetchImages(reader, startOf(next.min()), endOf(next.max()))
        }

        val reduce = LocalReduceMotion.current
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        when {
                            offset.x < size.width * 0.2f -> pager.turn(-1)
                            offset.x > size.width * 0.8f -> pager.turn(1)
                            else -> onToggleChrome()
                        }
                    }
                }
                .pointerInput(Unit) {
                    var dragged = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { dragged = 0f },
                        onDragEnd = { if (abs(dragged) > SWIPE_THRESHOLD_PX) pager.turn(if (dragged < 0) 1 else -1) },
                        onHorizontalDrag = { _, dx -> dragged += dx },
                    )
                },
        ) {
        AnimatedContent(
            targetState = slots,
            transitionSpec = {
                when (change) {
                    SpreadChange.Forward -> Motion.pageTurn(forward = true, reduce)
                    SpreadChange.Back -> Motion.pageTurn(forward = false, reduce)
                    SpreadChange.Jump -> Motion.crossfade(Motion.MEDIUM)
                    SpreadChange.Repage -> Motion.none
                }
            },
            label = "spread turn",
        ) { slots ->
        Row(Modifier.fillMaxSize()) {
            if (slots == listOf(pageCount)) {
                // The book ended on a right-hand page: the card follows alone.
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.widthIn(max = 440.dp)) { end() }
                }
            } else (if (slots.size == 1) slots + BLANK_PAGE else slots).forEachIndexed { i, p ->
                if (i == 1) {
                    // The gutter: a hairline that fades out at the ends.
                    Box(
                        Modifier.width(1.dp).fillMaxHeight().background(
                            Brush.verticalGradient(
                                0f to theme.background,
                                0.12f to theme.rule,
                                0.88f to theme.rule,
                                1f to theme.background,
                            ),
                        ),
                    )
                }
                val left = i == 0
                Column(
                    Modifier.weight(1f).fillMaxHeight().padding(
                        start = if (left) TEXT_PAGE_OUTER else TEXT_PAGE_INNER,
                        end = if (left) TEXT_PAGE_INNER else TEXT_PAGE_OUTER,
                        top = 28.dp,
                        bottom = 20.dp,
                    ),
                ) {
                    if (p == BLANK_PAGE) {
                        // The right-hand page before a document that starts on the left.
                    } else if (p == pageCount) {
                        // The end card in the empty right-hand page.
                        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            Box(Modifier.fillMaxWidth().heightIn(min = pageHeight - 48.dp), contentAlignment = Alignment.Center) {
                                Box(Modifier.widthIn(max = 440.dp)) { end() }
                            }
                        }
                    } else {
                        RunningLine(
                            start = if (left) title else "",
                            end = if (left) "" else chapters.lastOrNull { it.offset < endOf(p) }?.title.orEmpty(),
                            head = true,
                            color = theme.muted,
                            modifier = Modifier.height(36.dp),
                        )
                        // Clipped above and below only, so a box's edge just past the column still shows.
                        Box(
                            Modifier.weight(1f).fillMaxWidth().drawWithContent {
                                clipRect(left = -size.width, right = size.width * 2) { this@drawWithContent.drawContent() }
                            },
                        ) {
                            var pageLayout by remember(p, text) { mutableStateOf<TextLayoutResult?>(null) }
                            // Same width as the measured column, so lines break where they did there.
                            Text(
                                pageText(text, startOf(p), trimEnd(text.text, startOf(p), endOf(p))),
                                style = style,
                                inlineContent = sized.inlineContent,
                                onTextLayout = { pageLayout = it },
                                modifier = Modifier.requiredWidth(with(density) { current.columnPx.toDp() })
                                    .bookBoxes(reader, startOf(p), { pageLayout }, emPx, theme),
                            )
                        }
                        val footEnd = if (left) {
                            ""
                        } else {
                            val next = chapters.firstOrNull { it.offset >= endOf(p) }
                            pagesLeftLabel((next?.let { pageAt(it.offset) } ?: pageCount) - p - 1, inChapter = chapters.isNotEmpty())
                        }
                        RunningLine(
                            start = if (left) "$percent%" else "",
                            end = footEnd,
                            head = false,
                            color = theme.muted,
                            modifier = Modifier.height(30.dp),
                        )
                    }
                }
            }
        }
        }
        }
        if (chrome) {
            listOf(-1 to Alignment.CenterStart, 1 to Alignment.CenterEnd).forEach { (delta, where) ->
                IconButton(
                    onClick = { pager.turn(delta) },
                    enabled = if (delta < 0) slots.first() > 0 else !atEnd,
                    modifier = Modifier.align(where),
                ) {
                    Icon(
                        if (delta < 0) Icons.Rounded.ChevronLeft else Icons.Rounded.ChevronRight,
                        contentDescription = if (delta < 0) "Previous pages" else "Next pages",
                        tint = theme.muted,
                    )
                }
            }
        }
    }
}

/** [end] moved back past trailing whitespace, not before [start]. */
private fun trimEnd(text: String, start: Int, end: Int): Int {
    var e = end
    while (e > start && text[e - 1].isWhitespace()) e--
    return e
}

/** A running head (small tracked caps) or foot: [start] and [end] at either side. */
@Composable
private fun RunningLine(start: String, end: String, head: Boolean, color: Color, modifier: Modifier = Modifier) {
    val style = if (head) {
        MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.14.em)
    } else {
        MaterialTheme.typography.bodySmall
    }
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = if (head) Alignment.Top else Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            if (head) start.uppercase() else start,
            style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            if (head) end.uppercase() else end,
            style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
        )
    }
}
