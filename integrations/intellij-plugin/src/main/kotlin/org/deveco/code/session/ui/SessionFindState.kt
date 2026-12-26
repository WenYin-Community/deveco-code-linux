package org.deveco.code.session.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.SessionFindMatch
import org.deveco.code.session.model.sessionFindAnchorIndex
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.SelectionPoint
import org.deveco.code.session.ui.selection.exceedsDragThreshold

/** Hard cap on highlighted hits per text run, so a one-character query in a
 * very long body cannot turn into thousands of span styles. */
private const val MAX_HIGHLIGHTS_PER_TEXT = 500

/**
 * Live state of the in-conversation find bar.
 *
 * It is created above both the header bar and the conversation screen, so the
 * bar can live in the header while the screen owns matching, highlighting and
 * scrolling. The screen submits the hit list through [applyMatches]; the state
 * owns which occurrence is current, so a rescan can keep that occurrence instead
 * of resetting to the first one.
 */
@Stable
internal class SessionFindState(initialQuery: String = "") {
    var visible by mutableStateOf(false)
        private set

    /** A changed query invalidates every occurrence, so the current hit restarts at the first one. */
    private val queryState = mutableStateOf(initialQuery)
    var query: String
        get() = queryState.value
        set(value) {
            if (queryState.value == value) return
            queryState.value = value
            clearCurrent()
        }

    var activeIndex by mutableIntStateOf(0)
    var matchCount by mutableIntStateOf(0)

    /** Identity of the current occurrence, kept across rescans. */
    var activeItemId by mutableStateOf<String?>(null)
    var activeRunKey by mutableStateOf<String?>(null)
    var activeOrdinal by mutableIntStateOf(0)

    /** Bumped on every open so the input can take focus and select its text. */
    var focusTick by mutableIntStateOf(0)
        private set

    /** Wired by the conversation screen: move [delta] hits and scroll there. */
    internal var stepHandler: ((Int) -> Unit)? = null

    /** Wired by the conversation screen: make one occurrence current. */
    internal var selectHandler: ((String, String, Int) -> Unit)? = null

    fun open() {
        focusTick++
        visible = true
    }

    fun close() {
        visible = false
        query = ""
        clearCurrent()
        matchCount = 0
    }

    fun step(delta: Int) {
        stepHandler?.invoke(delta)
    }

    /** A click on a painted occurrence makes exactly that occurrence current. */
    fun selectHit(itemId: String?, runKey: String, ordinal: Int) {
        if (itemId == null) return
        selectHandler?.invoke(itemId, runKey, ordinal)
    }

    fun reset(initialQuery: String) {
        visible = false
        query = initialQuery
        clearCurrent()
        matchCount = 0
        stepHandler = null
        selectHandler = null
    }

    /** A new query starts at the first hit; an old one must not keep its occurrence. */
    fun resetAnchor() {
        clearCurrent()
    }

    /** Adopts a freshly scanned hit list, keeping the current occurrence when it still exists. */
    fun applyMatches(matches: List<SessionFindMatch>) {
        matchCount = matches.size
        val index = sessionFindAnchorIndex(matches, activeItemId, activeRunKey, activeOrdinal)
        setCurrent(matches, index)
    }

    fun setCurrent(matches: List<SessionFindMatch>, index: Int) {
        activeIndex = index.coerceIn(0, matches.lastIndex.coerceAtLeast(0))
        val match = matches.getOrNull(activeIndex)
        activeItemId = match?.itemId
        activeRunKey = match?.runKey
        activeOrdinal = match?.ordinal ?: 0
    }

    fun isCurrentHit(itemId: String?, runKey: String, ordinal: Int): Boolean =
        visible &&
            query.isNotBlank() &&
            activeItemId != null &&
            activeItemId == itemId &&
            activeRunKey == runKey &&
            activeOrdinal == ordinal

    fun isCurrentRun(itemId: String?, runKey: String): Boolean =
        visible && query.isNotBlank() && activeItemId != null && activeItemId == itemId && activeRunKey == runKey

    private fun clearCurrent() {
        activeIndex = 0
        activeItemId = null
        activeRunKey = null
        activeOrdinal = 0
    }
}

/**
 * The find state of the surrounding conversation, or null where no search can
 * be active (file preview, extension panels).
 */
internal val LocalSessionFindState = staticCompositionLocalOf<SessionFindState?> { null }

/**
 * Marks the transcript row whose hits belong to it, so a painter can tell
 * whether one of its own occurrences is the current hit.
 */
internal val LocalSessionFindItemId = staticCompositionLocalOf<String?> { null }

@Composable
internal fun ProvideSessionFindItem(itemId: String, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSessionFindItemId provides itemId, content = content)
}

/** The query currently being highlighted, or empty while no search is active. */
@Composable
internal fun sessionFindQuery(): String {
    val state = LocalSessionFindState.current ?: return ""
    return if (state.visible) state.query else ""
}

/** The style of one occurrence: weak for every hit, strong for the single current one. */
internal fun findHitSpanStyle(state: SessionFindState, itemId: String?, runKey: String, ordinal: Int): SpanStyle =
    SpanStyle(
        background = if (state.isCurrentHit(itemId, runKey, ordinal)) {
            DevEcoTheme.searchHighlightActive
        } else {
            DevEcoTheme.searchHighlight
        },
        color = DevEcoTheme.searchHighlightForeground,
    )

/** Case-insensitive, literal occurrences of [query] in [text]. */
internal fun findHighlightRanges(text: String, query: String): List<IntRange> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val ranges = mutableListOf<IntRange>()
    var index = text.indexOf(needle, 0, ignoreCase = true)
    while (index >= 0 && ranges.size < MAX_HIGHLIGHTS_PER_TEXT) {
        ranges.add(index until (index + needle.length))
        index = text.indexOf(needle, index + needle.length, ignoreCase = true)
    }
    return ranges
}

/**
 * [text] with every occurrence of the active query highlighted, each one as its
 * own span so only the current occurrence gets the stronger color. Callers that
 * already build an [AnnotatedString] keep their own spans by adding the hits to
 * their builder with [addFindHighlights].
 */
@Composable
internal fun findHighlightedText(text: String, runKey: String): AnnotatedString {
    val state = LocalSessionFindState.current ?: return AnnotatedString(text)
    val itemId = LocalSessionFindItemId.current
    return buildAnnotatedString {
        append(text)
        addFindHighlights(text, state, itemId, runKey)
    }
}

/** Adds the find hits of [text] to a builder that already carries its own spans. */
internal fun AnnotatedString.Builder.addFindHighlights(
    text: String,
    state: SessionFindState?,
    itemId: String?,
    runKey: String,
    base: Int = 0,
): AnnotatedString.Builder = apply {
    val query = state?.takeIf { it.visible }?.query ?: return@apply
    findHighlightRanges(text, query).forEachIndexed { ordinal, range ->
        addStyle(findHitSpanStyle(state, itemId, runKey, ordinal), base + range.first, base + range.last + 1)
    }
}

/**
 * Scrolls the current hit of this run into view through its scrollable
 * ancestor, so the list scrolls and never the window. With a [layout] the exact
 * hit is revealed; without one the whole run is, which is all a single-line run
 * needs.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.findHitReveal(
    runKey: String,
    layout: State<TextLayoutResult?>? = null,
): Modifier {
    val state = LocalSessionFindState.current ?: return this
    val itemId = LocalSessionFindItemId.current
    val requester = remember { BringIntoViewRequester() }
    val isCurrentRun = state.isCurrentRun(itemId, runKey)
    val activeOrdinal = state.activeOrdinal
    LaunchedEffect(isCurrentRun, activeOrdinal, state.query, layout?.value) {
        if (!isCurrentRun) return@LaunchedEffect
        withFrameNanos { }
        val textLayout = layout?.value ?: return@LaunchedEffect requester.bringIntoView()
        val range = findHighlightRanges(textLayout.layoutInput.text.text, state.query)
            .getOrNull(activeOrdinal)
            ?: return@LaunchedEffect
        val length = textLayout.layoutInput.text.length
        val start = range.first.coerceIn(0, length)
        val end = (range.last + 1).coerceIn(0, length)
        if (start >= end) return@LaunchedEffect requester.bringIntoView()
        val first = textLayout.getBoundingBox(start)
        val last = textLayout.getBoundingBox(end - 1)
        requester.bringIntoView(Rect(first.left, first.top, last.right, last.bottom))
    }
    return this.bringIntoViewRequester(requester)
}

/** The layout of a painted run, so its reveal can address one occurrence instead of the whole run. */
@Composable
internal fun rememberFindHitLayout(): MutableState<TextLayoutResult?> = remember { mutableStateOf(null) }

/**
 * Makes a click on a painted occurrence current. The tap is observed on the
 * initial pass and never consumed, so text selection and links keep working
 * exactly as before.
 */
@Composable
internal fun Modifier.findHitTap(
    runKey: String,
    layout: State<TextLayoutResult?>,
): Modifier {
    val state = LocalSessionFindState.current ?: return this
    val itemId = LocalSessionFindItemId.current
    if (!state.visible || state.query.isBlank()) return this
    val dragActive = LocalSelectionDragActive.current
    if (dragActive) return this
    return this.pointerInput(itemId, runKey, state.query, dragActive) {
        val threshold = viewConfiguration.touchSlop
        awaitPointerEventScope {
            while (true) {
                val down = awaitPointerEvent(PointerEventPass.Initial)
                if (down.type != PointerEventType.Press) continue
                val downChange = down.changes.firstOrNull { it.pressed } ?: continue
                val position = downChange.position
                var event = down
                var movedBeyondThreshold = false
                while (event.changes.any { it.pressed }) {
                    event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == downChange.id }
                        ?: event.changes.firstOrNull()
                        ?: continue
                    if (!movedBeyondThreshold &&
                        exceedsDragThreshold(
                            SelectionPoint(position.x, position.y),
                            SelectionPoint(change.position.x, change.position.y),
                            threshold,
                        )
                    ) {
                        movedBeyondThreshold = true
                    }
                }
                if (movedBeyondThreshold) continue
                val textLayout = layout.value ?: continue
                val offset = textLayout.getOffsetForPosition(position)
                findHighlightRanges(textLayout.layoutInput.text.text, state.query)
                    .indexOfFirst { offset >= it.first && offset <= it.last + 1 }
                    .takeIf { it >= 0 }
                    ?.let { state.selectHit(itemId, runKey, it) }
            }
        }
    }
}
