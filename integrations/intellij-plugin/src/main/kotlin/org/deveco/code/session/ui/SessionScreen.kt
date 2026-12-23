package org.deveco.code.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.*
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.tool.parseTodoDockItems
import org.deveco.code.session.model.findSessionMatches
import org.deveco.code.session.model.SessionFindContent
import org.deveco.code.session.panel.PanelTabType
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.TurnFooterAnchors
import org.deveco.code.session.model.conversation.conversationRows
import org.deveco.code.session.model.conversation.groupMessages
import org.deveco.code.session.model.conversation.isTodoTool
import org.deveco.code.session.model.conversation.promptAnchorsByGroupId
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.resolveConversationRowPosition
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.model.conversation.turnFooterAnchors
import org.deveco.code.session.model.interaction.InteractionState
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.ui.composer.SessionComposer
import org.deveco.code.session.ui.composer.TodoDock
import org.deveco.code.session.ui.composer.ImageViewerPopup
import org.deveco.code.session.ui.composer.LocalImagePreview
import org.deveco.code.session.ui.composer.QueuedPromptsPanel
import org.deveco.code.session.ui.messages.ElicitationDialog
import org.deveco.code.session.ui.messages.MessageTimeFormatter
import org.deveco.code.session.ui.messages.SubagentCompletionCard
import org.deveco.code.session.ui.messages.SubagentSummaryRow
import org.deveco.code.session.ui.messages.SubagentState
import org.deveco.code.session.ui.messages.SuggestedPrompts
import org.deveco.code.session.ui.messages.TurnFooter
import org.deveco.code.session.ui.messages.completionBannerSlots
import org.deveco.code.session.ui.markdown.LocalMarkdownDetailsExpansion
import org.deveco.code.session.ui.messages.tool.chatSessionActionLabel
import org.deveco.code.session.ui.messages.tool.chatSessionStatusLabel
import org.deveco.code.session.ui.selection.ConversationSelectionHost
import org.deveco.code.session.ui.selection.ConversationSelectionRegion
import org.deveco.code.session.ui.selection.SelectionCardInputs
import org.deveco.code.session.ui.selection.SelectionCardTexts
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.session.ui.selection.selectionOuterListViewport
import org.deveco.code.session.ui.selection.selectionTurnFooters
import org.deveco.code.session.ui.selection.turnSummarySlots
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.SessionViewportState
import org.deveco.code.session.model.subagentChildId
import org.deveco.code.session.model.subagentDisplayState
import org.deveco.code.session.model.subagentListItems
import org.deveco.code.session.model.subagentOrdinal
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val WIDE_WIDTH_THRESHOLD = 784.dp

// Keep enough room for the conversation when the side panel narrows the chat.
private val PROMPT_RAIL_MIN_CONTENT_WIDTH = 480.dp

// Nudges the welcome block above the exact center without changing its height.
private val WELCOME_VERTICAL_OFFSET = 16.dp

// Pulls the hero farther from the composer without moving the composer itself.
private val WELCOME_HERO_OFFSET = 32.dp

/** How long a content change settles before the find hits are rescanned. */
private const val FIND_CONTENT_SETTLE_MS = 120L

/**
 * Clamps a requested subagent pane width against the window-derived maximum.
 * The effective minimum shrinks with the maximum, so coerceIn can never see
 * min > max (which would throw) on narrow windows.
 */
internal fun clampPanelWidth(requested: Dp, maximum: Dp): Dp =
    requested.coerceIn(minOf(PANEL_MIN_WIDTH, maximum), maximum)

@Composable
internal fun SessionScreen(
    project: Project,
    controller: SessionController,
    restoredStateProvider: () -> SessionViewState?,
    currentDraft: String,
    onOpenFile: (ToolFileLocation) -> Unit,
    onViewportChanged: (SessionViewportState) -> Unit,
    onDraftChanged: (String) -> Unit,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot> = emptyMap(),
    onOpenPanelView: (PanelTabType, String?) -> Unit = { _, _ -> },
    rightPanelVisible: Boolean = false,
    onOpenUrl: (String) -> Unit = { SessionLinkOpener.openExternally(it) },
    onPromptBookmarksChanged: (Set<String>) -> Unit = {},
    onViewedTurnsChanged: (Set<String>) -> Unit = {},
    onFindQueryChanged: (String) -> Unit = {},
    findState: SessionFindState? = null,
    welcomeHero: (@Composable (Modifier) -> Unit)? = null,
    centerComposerOnWelcome: Boolean = true,
    allowMessageFork: Boolean = true,
    dragOverHighlight: Boolean = false,
) {
    // Tab switches dispose the Compose composition and rebuild it from scratch.
    // Reading the provider here (instead of a construction-time snapshot) makes
    // the rebuilt session resume from the live viewport captured before the
    // switch; remember {} keeps it fixed for the lifetime of one composition.
    val restoredState = remember { restoredStateProvider() }
    // The find bar itself lives in the header, above this screen, so it must
    // outlive a composition rebuild; a screen without a shared state (side
    // chat, preview) keeps its own and renders the bar in place.
    val find = findState ?: remember { SessionFindState(restoredState?.findQuery.orEmpty()) }
    val markdownDetailsExpansion = remember { mutableStateMapOf<String, Boolean>() }
    val turnChangesExpanded = remember { mutableStateMapOf<String, Boolean>() }
    var previewImageBytes by remember { mutableStateOf<ByteArray?>(null) }
    SessionMarkdownTheme(project) {
        CompositionLocalProvider(
            LocalImagePreview provides { bytes -> previewImageBytes = bytes },
            LocalSessionFindState provides find,
            LocalMarkdownDetailsExpansion provides markdownDetailsExpansion,
        ) {
            SessionContent(
                project,
                controller,
                restoredState,
                currentDraft,
                onOpenFile,
                onViewportChanged,
                onDraftChanged,
                turnChangesByPromptOrdinal,
                onOpenPanelView,
                rightPanelVisible,
                onOpenUrl,
                onPromptBookmarksChanged,
                onViewedTurnsChanged,
                onFindQueryChanged,
                find,
                findState,
                welcomeHero,
                centerComposerOnWelcome,
                allowMessageFork,
                dragOverHighlight,
                markdownDetailsExpansion,
                turnChangesExpanded,
            )
            previewImageBytes?.let { bytes ->
                ImageViewerPopup(imageBytes = bytes, onDismiss = { previewImageBytes = null })
            }
        }
    }
}

@Composable
private fun SessionContent(
    project: Project,
    controller: SessionController,
    restoredState: SessionViewState?,
    currentDraft: String,
    onOpenFile: (ToolFileLocation) -> Unit,
    onViewportChanged: (SessionViewportState) -> Unit,
    onDraftChanged: (String) -> Unit,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot>,
    onOpenPanelView: (PanelTabType, String?) -> Unit,
    rightPanelVisible: Boolean,
    onOpenUrl: (String) -> Unit,
    onPromptBookmarksChanged: (Set<String>) -> Unit,
    onViewedTurnsChanged: (Set<String>) -> Unit,
    onFindQueryChanged: (String) -> Unit,
    find: SessionFindState,
    findState: SessionFindState?,
    welcomeHero: (@Composable (Modifier) -> Unit)?,
    centerComposerOnWelcome: Boolean,
    allowMessageFork: Boolean,
    dragOverHighlight: Boolean = false,
    markdownDetailsExpansion: MutableMap<String, Boolean>,
    turnChangesExpanded: MutableMap<String, Boolean>,
) {
    val messages = controller.conversationThread.items()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val groupBringIntoViewRequesters = remember {
        mutableMapOf<String, BringIntoViewRequester>()
    }
    var followTail by remember { mutableStateOf(restoredState?.followTail ?: true) }
    var restoringPosition by remember { mutableStateOf(restoredState != null) }
    // The suggestion capsule hovered right now, previewed (ghosted) in the
    // composer; the composer only receives it while the pointer stays over a
    // capsule and the real draft text is restored when it leaves.
    var hoveredSuggestion by remember { mutableStateOf<String?>(null) }
    // The capsule the user clicked: its text is dropped into the composer for
    // editing (never sent automatically), then this returns to null.
    var pendingSuggestion by remember { mutableStateOf<String?>(null) }
    var selectionActive by remember { mutableStateOf(false) }
    // In-flight programmatic scroll count. Programmatic scrolls can overlap (e.g. the
    // send animation while a streaming chunk triggers tail auto-scroll); with a plain
    // boolean the first finisher's reset would unprotect the other's in-flight scroll,
    // letting it be misread as a user scroll and disabling follow-tail. Writers
    // increment/decrement around their scroll; readers test for zero.
    val autoScrolling = remember { mutableIntStateOf(0) }
    var contentLayoutVersion by remember { mutableIntStateOf(0) }
    var promptBookmarks by remember { mutableStateOf(restoredState?.promptBookmarks.orEmpty()) }
    var viewedTurnIds by remember { mutableStateOf(restoredState?.viewedTurnIds.orEmpty()) }
    var composerFocusTick by remember { mutableIntStateOf(0) }
    var pinnedPromptId by remember { mutableStateOf<String?>(null) }
    // `conversationThread.items()` returns a plain list snapshot, so it must be read inside the
    // derived block: capturing the list above would freeze the transcript at the first
    // composition and never observe appended/removed messages.
    val anchorGroups by remember {
        derivedStateOf {
            groupMessages(controller.conversationThread.items())
                // Server-injected model-facing messages (background task notifications)
                // must not occupy a row at all, else their padding shows as a blank band.
                .filter { group ->
                    when (val parent = group.parent) {
                        is ConversationItem.User -> !parent.internalOnly
                        is ConversationItem.System -> parent.turnBoundary || !parent.internalOnly
                        is ConversationItem.Assistant -> true
                    }
                }
                // Keep abnormal blank AGENT placeholders in the anchor stream so the
                // turn-level terminal state can be derived; they are removed from the
                // rendered group list below.
                .filter { group ->
                    val parent = group.parent
                    parent !is ConversationItem.Assistant.Text ||
                        parent.text.isNotBlank() ||
                        parent.interrupted ||
                        parent.errorText != null
                }
                // Todo calls live in the dock; drop the whole group so no empty slot remains.
                .filter { group ->
                    val parent = group.parent
                    parent !is ToolItem || !isTodoDockSource(parent)
                }
        }
    }
    // Turn boundaries participate in footer/status/copy grouping but are invisible;
    // the compaction divider is the one boundary that renders (TUI parity).
    val anchors by remember(anchorGroups) {
        derivedStateOf {
            turnFooterAnchors(anchorGroups) { controller.conversationThread.sourceMessageId(it) }
        }
    }
    val terminalAnchorIds = remember(anchors) {
        anchors.terminalStatusByAnchorId.keys
    }
    val anchorItemsById = remember(anchorGroups) {
        anchorGroups.associate { it.parent.id to it.parent }
    }
    // Blank AGENT placeholders only contribute terminal status and never render a row.
    val groups = anchorGroups.filterNot {
        val parent = it.parent
        (parent is ConversationItem.System && parent.turnBoundary && !parent.compactionDivider) ||
            (parent is ConversationItem.Assistant.Text &&
                parent.text.isBlank() &&
                parent.id !in terminalAnchorIds)
    }
    val suggestedPrompts = if (
        controller.suggestedPrompts.isNotEmpty() && !controller.responding && !controller.serverTurn
    ) {
        controller.suggestedPrompts
    } else {
        emptyList()
    }
    val activeActivityId = controller.conversationThread.activeActivityId
    val activeTurnStartIndex = remember(
        groups,
        controller.responding,
        controller.serverTurn,
        activeActivityId,
    ) {
        if (!controller.responding && !controller.serverTurn) {
            null
        } else {
            val activeItemIds = activeActivityId
                ?.let(controller.conversationThread::activity)
                ?.items
                ?.mapTo(mutableSetOf()) { it.id }
                .orEmpty()
            groups.indexOfFirst { group ->
                group.parent.id in activeItemIds ||
                    group.children.any { it.id in activeItemIds }
            }
                .takeIf { it >= 0 }
                ?: groups.indexOfLast { (it.parent as? ConversationItem.User)?.internalOnly == false }
                    .takeIf { it >= 0 }
                ?: 0
        }
    }
    val standaloneSystemIds = remember(groups) {
        derivedStateOf {
            groups.mapNotNullTo(mutableSetOf()) { group ->
                val system = group.parent as? ConversationItem.System ?: return@mapNotNullTo null
                val permissionState = controller.permissionInteraction(system.id)?.state
                system.id.takeIf {
                    system.creditExhausted ||
                        permissionState == InteractionState.PENDING ||
                        permissionState == InteractionState.REJECTED
                }
            }
        }
    }
    val rows = remember(groups, activeTurnStartIndex, standaloneSystemIds.value) {
        conversationRows(
            groups,
            activeTurnStartIndex,
            standaloneSystemIds = standaloneSystemIds.value,
        )
    }
    val activeActivityFallbacks = run {
        if (activeTurnStartIndex == null) return@run emptyMap()
        val fallbacks = mutableMapOf<String, Boolean>()
        var previousExpanded: Boolean? = null
        rows.forEach { row ->
            when (row) {
                is ConversationRow.Process -> previousExpanded = null
                is ConversationRow.Activity -> {
                    val explicit = controller.expandedTools[row.id]
                    val prior = previousExpanded
                    if (explicit == null && prior != null) {
                        fallbacks[row.id] = prior
                    }
                    previousExpanded = explicit ?: prior ?: false
                }

                else -> Unit
            }
        }
        fallbacks
    }
    // The scan must see the same folds the list draws. A finished process starts
    // expanded, and an active activity row inherits the previous row's state.
    val defaultExpandedProcesses = rows.filterIsInstance<ConversationRow.Process>()
        .mapNotNull { row ->
            val status = row.groups.asReversed().firstNotNullOfOrNull { indexed ->
                anchors.terminalStatusByAnchorId[indexed.group.parent.id]
            }
            (row.activityRowId ?: row.id).takeIf { processStartsExpanded(status) }
        }
        .toSet()
    val promptByAnchor = remember(anchorGroups) { promptAnchorsByGroupId(anchorGroups) }
    val promptOrdinalById = remember(groups) {
        var ordinal = 0
        buildMap {
            groups.forEach { group ->
                val prompt = group.parent as? ConversationItem.User
                if (prompt != null && !prompt.internalOnly) put(prompt.id, ordinal++)
            }
        }
    }
    // Completed subagents re-appear as clickable cards at the stream position
    // where each child finished, i.e. slotted after the group that was current
    // at its completion stamp.
    val ownerThread = controller.conversationThread
    val completionBanners = completionBannerSlots(
        groups,
        ownerThread.subagentListItems().mapNotNull { item ->
            val completedAt = item.completedAt.takeIf { it > 0 } ?: item.createdAt
            if (ownerThread.subagentDisplayState(item) == SubagentState.COMPLETED && completedAt > 0) {
                item to completedAt
            } else {
                null
            }
        },
    )
    val summarySlots = turnSummarySlots(
        groups = groups,
        anchors = anchors,
        anchorItemsById = anchorItemsById,
        stateOf = ownerThread::subagentDisplayState,
    )
    // Remembered so the copy-text callback identity stays stable across recompositions;
    // the lambdas use the exact bundle keys/formats the renderers paint.
    val cardTexts = remember(ownerThread) {
        SelectionCardTexts(
            summaryCountTextOf = { count ->
                if (count == 1) {
                    MyMessageBundle.message("subagents.coordinated.count.one")
                } else {
                    MyMessageBundle.message("subagents.coordinated.count", count)
                }
            },
            changeCardTitleOf = { count -> MyMessageBundle.message("session.turn.changes.files", count) },
            chatSessionActionOf = ::chatSessionActionLabel,
            chatSessionStatusOf = ::chatSessionStatusLabel,
        )
    }
    val cardInputs = SelectionCardInputs(
        turnChangesExpanded = turnChangesExpanded.toMap(),
        completionBanners = completionBanners,
        turnSummarySlots = summarySlots,
        turnFooters = selectionTurnFooters(
            groups = groups,
            anchors = anchors,
            anchorItemsById = anchorItemsById,
            promptByAnchor = promptByAnchor,
            promptOrdinalById = promptOrdinalById,
            turnChangesByPromptOrdinal = turnChangesByPromptOrdinal,
            turnChangeErrorForPrompt = { id -> id?.let(controller.turnChangeErrors::get) },
            basePath = project.basePath,
        ),
        texts = cardTexts,
    )
    // Row decorations (activity headers, completion banners, turn footers and
    // change cards) live outside MessageGroup, so their visible text is fed to
    // the scanner explicitly.
    val searching = find.visible && find.query.isNotBlank()
    val findDecorations = if (!searching) {
        emptyList()
    } else {
        sessionFindDecorations(
            rows = rows,
            anchors = anchors,
            anchorItemsById = anchorItemsById,
            promptByAnchor = promptByAnchor,
            promptOrdinalById = promptOrdinalById,
            turnChangesByPromptOrdinal = turnChangesByPromptOrdinal,
            turnChangesExpanded = turnChangesExpanded,
            completionBanners = completionBanners,
            expandedTools = controller.expandedTools,
            defaultExpandedProcesses = defaultExpandedProcesses,
            turnChangeErrorForPrompt = { id -> id?.let(controller.turnChangeErrors::get) },
        )
    }
    // Only what the list paints can match, so expanding or collapsing a reasoning
    // block or a tool body changes the hit list without any extra wiring.
    // A plain snapshot of everything a scan reads. Reading the live expansion maps
    // inside the derived block would rescan per keystroke of a stream, so the
    // content is collected as one value and settled by the debounce below.
    val findContent = SessionFindContent(
        rows = rows,
        expandedThoughts = controller.expandedThoughts.toMap(),
        expandedTools = controller.expandedTools.toMap(),
        commands = controller.commands,
        defaultExpandedProcesses = defaultExpandedProcesses,
        inheritedActivityExpansion = activeActivityFallbacks,
        expandedMarkdownDetails = if (searching) markdownDetailsExpansion.toMap() else emptyMap(),
        decorations = findDecorations,
    )
    var scannedContent by remember(find) { mutableStateOf(findContent) }
    val findMatches by remember(find) {
        derivedStateOf {
            if (!find.visible) {
                emptyList()
            } else {
                findSessionMatches(
                    scannedContent.rows,
                    find.query,
                    scannedContent.expandedThoughts,
                    scannedContent.expandedTools,
                    scannedContent.commands,
                    scannedContent.defaultExpandedProcesses,
                    scannedContent.inheritedActivityExpansion,
                    scannedContent.expandedMarkdownDetails,
                    scannedContent.decorations,
                )
            }
        }
    }
    // Typing must count at once; a content change settles for a moment first so a
    // streaming reply or an expand does not rescan per frame.
    LaunchedEffect(findContent) {
        if (scannedContent == findContent) return@LaunchedEffect
        if (find.query.isBlank()) {
            scannedContent = findContent
            return@LaunchedEffect
        }
        delay(FIND_CONTENT_SETTLE_MS)
        scannedContent = findContent
    }
    // The hit list is rescanned whenever the query or the painted content changes,
    // so the count and the current occurrence follow an expand, a collapse or a
    // streaming chunk without any extra wiring.
    LaunchedEffect(find.visible, find.query, findMatches) {
        find.applyMatches(findMatches)
    }
    LaunchedEffect(find.query) {
        // Persist the query per session, debounced so typing does not write the
        // view state on every keystroke.
        delay(300)
        onFindQueryChanged(find.query)
    }
    val viewportPromptId by remember(rows) {
        derivedStateOf {
            currentPromptIdAtRows(
                rows = rows,
                firstVisibleIndex = listState.firstVisibleItemIndex,
                atBottom = listState.layoutInfo.visibleItemsInfo.isNotEmpty() &&
                    !listState.canScrollForward,
            )
        }
    }
    val currentPromptId = pinnedPromptId ?: viewportPromptId
    LaunchedEffect(groups) {
        if (pinnedPromptId != null && groups.none { it.parent.id == pinnedPromptId }) {
            pinnedPromptId = null
        }
    }
    // The find handler below is installed once, so it must not close over a
    // transcript snapshot: a late history load or a new turn replaces groups.
    val currentGroups by rememberUpdatedState(groups)
    val currentRows by rememberUpdatedState(rows)

    fun jumpToGroup(groupIndex: Int, itemId: String? = null, preciseReveal: Boolean = false) {
        val targetGroups = currentGroups
        // The stored group index can predate a rescan; the stable item id wins.
        val targetGroupIndex = itemId
            ?.let { id -> targetGroups.indexOfFirst { it.parent.id == id } }
            ?.takeIf { it >= 0 }
            ?: groupIndex
        if (targetGroupIndex !in targetGroups.indices) return
        val targetRows = currentRows
        val rowIndex = targetRows.indexOfFirst { row ->
            row.groups.any { it.index == targetGroupIndex }
        }
        if (rowIndex < 0) return
        val row = targetRows[rowIndex]
        val reveal = conversationRowReveal(row, targetGroupIndex)
        if (reveal.expandRow) controller.expandedTools[row.id] = true
        reveal.batchKey?.let { key -> controller.expandedTools[key] = true }
        val targetId = targetGroups[targetGroupIndex].parent.id
        followTail = false
        scope.launch {
            try {
                withFrameNanos { }
                withFrameNanos { }
                // The target text owns the final find scroll. Revealing its whole
                // group afterwards would move a hit at the bottom of a tall group
                // back outside the viewport.
                if (preciseReveal && groupBringIntoViewRequesters[targetId] != null) return@launch
                autoScrolling.value += 1
                try {
                    val requester = groupBringIntoViewRequesters[targetId]
                    if (requester != null) {
                        requester.bringIntoView()
                    } else {
                        listState.animateScrollToItem(rowIndex)
                        withFrameNanos { }
                        groupBringIntoViewRequesters[targetId]?.bringIntoView()
                    }
                } finally {
                    autoScrolling.value -= 1
                }
            } catch (_: CancellationException) {
                // A newer navigation superseded this one.
            }
        }
    }

    fun closeFind() {
        find.close()
        composerFocusTick++
    }

    // Previous/next step one occurrence, not one row, and wrap around so the
    // buttons never dead-end at either end.
    fun stepFind(delta: Int) {
        if (findMatches.isEmpty()) return
        val next = (find.activeIndex + delta).mod(findMatches.size)
        val match = findMatches[next]
        find.setCurrent(findMatches, next)
        jumpToGroup(match.groupIndex, match.itemId, preciseReveal = true)
    }
    DisposableEffect(find) {
        find.stepHandler = { delta -> stepFind(delta) }
        find.selectHandler = { itemId, runKey, ordinal ->
            val index = findMatches.indexOfFirst {
                it.itemId == itemId && it.runKey == runKey && it.ordinal == ordinal
            }
            if (index >= 0) find.setCurrent(findMatches, index)
        }
        onDispose {
            find.stepHandler = null
            find.selectHandler = null
        }
    }

    fun togglePromptBookmark(promptId: String) {
        promptBookmarks = if (promptId in promptBookmarks) {
            promptBookmarks - promptId
        } else {
            promptBookmarks + promptId
        }
        onPromptBookmarksChanged(promptBookmarks)
    }
    LaunchedEffect(groups.map { it.parent.id }, viewedTurnIds) {
        val changed = promptByAnchor.entries.mapNotNull { (anchor, prompt) ->
            if (anchor in viewedTurnIds || prompt.id in viewedTurnIds) return@mapNotNull null
            val rowIndex = rows.indexOfFirst { row ->
                row.groups.any { it.group.parent.id == anchor }
            }
            anchor.takeIf {
                rowIndex >= 0 && rowIndex <= (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1)
            }
        }.toSet()
        if (changed.isNotEmpty()) {
            viewedTurnIds += changed
            onViewedTurnsChanged(viewedTurnIds)
        }
    }
    // Item keys in LazyColumn content order, feeding the scrollbar's persistent height cache.
    // Rebuilt on every composition: a remember/derivedStateOf cache here goes stale —
    // the lambda only reads plain locals (groups, controller.responding), so the derived
    // value is computed once and never invalidated, leaving the scrollbar adapter with a
    // 1-key list and a content height of ~30px forever (thumb never drawn).
    val itemKeys = buildList<Any> {
        rows.forEach { add(it.id) }
        if (controller.responding || controller.serverTurn) add("loading-indicator")
        if (suggestedPrompts.isNotEmpty()) add("suggested-prompts")
        add("conversation-bottom-anchor")
    }
    val editorBackground = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.defaultBackground.toComposeColor()
    val conversationBackground = editorBackground
    val card = JBColor.namedColor("Editor.SearchField.background", 0x27282C).toComposeColor()
    val inputBackground = DevEcoTheme.inputBackground
    val muted = JBColor.namedColor("Label.infoForeground", 0x868A91).toComposeColor()
    val accent = DevEcoTheme.accent

    // Created before the scroll effects so the tail auto-scroll can ask the adapter
    // whether the user is currently interacting with the scrollbar.
    val scrollbarAdapter = rememberCachedScrollbarAdapter(listState, itemKeys)

    SessionViewportTrackingEffect(listState, rows, followTail, onViewportChanged)
    SessionFollowTailViewportEffect(listState, rows, followTail, onViewportChanged)
    SessionScrollTrackingEffect(listState, autoScrolling) { followTail = it }
    SessionCanScrollForwardEffect(listState, autoScrolling, restoringPosition) { followTail = it }
    SessionTailAutoScrollEffect(
        listState, messages, rows, followTail, restoringPosition, contentLayoutVersion, autoScrolling,
        selectionActive = selectionActive,
        isScrollbarInteracting = { scrollbarAdapter.scrollbarInteracting },
    )
    LaunchedEffect(suggestedPrompts) {
        if (suggestedPrompts.isEmpty() || restoringPosition || !followTail) return@LaunchedEffect
        withFrameNanos { }
        withFrameNanos { }
        if (restoringPosition || !followTail || !listState.canScrollForward ||
            listState.isScrollInProgress || scrollbarAdapter.scrollbarInteracting
        ) return@LaunchedEffect
        autoScrolling.value += 1
        try {
            listState.scrollToItem((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
            withFrameNanos { }
        } finally {
            autoScrolling.value -= 1
        }
    }
    SessionRestorePositionEffect(
        // A running prompt clears controller.ready, so gating on ready alone
        // would strand restoringPosition=true after a mid-turn tab switch
        // (the composition rebuild) and block tail-follow for the rest of the
        // turn. responding means the message list is live, so restoring now
        // is safe even while ready is false. A server-side turn streams too,
        // so it keeps the list live the same way.
        listState, messages, rows, controller.ready || controller.responding || controller.serverTurn, controller.sessionLoading, restoredState, restoringPosition,
        onRestoringPositionChanged = { restoringPosition = it },
        autoScrolling = autoScrolling,
    )

    // Force scroll-to-tail whenever the user explicitly submits a prompt (clicking Send,
    // pressing Enter, or auto-prompt from build errors). This overrides the followTail lock
    // that may have been set when the user scrolled up to read previous messages.
    // seenSendTick skips the initial launch: tab switches rebuild the composition, and
    // re-running this with a stale non-zero sendTick would yank the restored view back
    // to the bottom on every switch back.
    var seenSendTick by remember { mutableStateOf(controller.sendTick) }
    LaunchedEffect(controller.sendTick) {
        if (controller.sendTick == 0 || controller.sendTick == seenSendTick || messages.isEmpty()) return@LaunchedEffect
        seenSendTick = controller.sendTick
        pinnedPromptId = null
        followTail = true
        // Wait two frames so the newly added conversation item completes layout before we scroll.
        withFrameNanos { }
        withFrameNanos { }
        autoScrolling.value += 1
        try {
            listState.animateScrollToItem(rows.size)
        } finally {
            autoScrolling.value -= 1
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(editorBackground)) {
        val sessionWidth = maxWidth
        Row(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            event.key == Key.F &&
                                (event.isCtrlPressed || event.isMetaPressed) &&
                                controller.editingPrompt == null -> {
                                find.open()
                                true
                            }
                            // The find bar owns Esc while it is open, so the
                            // conversation never sees a stray Escape.
                            event.key == Key.Escape && find.visible -> {
                                closeFind()
                                true
                            }
                            else -> false
                        }
                    },
            ) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = 12.dp, bottom = 12.dp)
                .clipToBounds()
                .consumeUnhandledWheel(),
        ) {
            Row(Modifier.fillMaxSize()) {
                ConversationSelectionRegion(
                    sessionKey = controller.conversationThread,
                    listState = listState,
                    autoScrolling = autoScrolling,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                ) {
                    Box(
                        Modifier.widthIn(max = WIDE_WIDTH_THRESHOLD).fillMaxWidth()
                            .fillMaxHeight().background(conversationBackground),
                    ) {
                // On a fresh session the hero and the composer form one vertically
                // centered block; the first sent prompt animates the composer down
                // to the bottom. welcomeAnim drives the equal top/bottom spacer
                // weights, the conversation box's inverse weight, the hero's fade,
                // and the dot matrix, so all of it moves as one relayout. The
                // composer keeps one call site, so its state and focus survive the
                // transition.
                val welcomeMode = messages.isEmpty() && !controller.responding
                val welcomeAnim = remember { Animatable(if (welcomeMode) 1f else 0f) }
                // Only a real send animates: admitTurn bumps sendTick in the same
                // synchronous step that flips welcomeMode, so a changed tick
                // separates "user submitted" from "messages arrived in a load".
                // History loads, tab switches, and new tabs snap both directions.
                var sendTickAtWelcome by remember { mutableStateOf(controller.sendTick) }
                LaunchedEffect(welcomeMode) {
                    if (welcomeMode) {
                        sendTickAtWelcome = controller.sendTick
                        welcomeAnim.snapTo(1f)
                    } else if (controller.sendTick != sendTickAtWelcome && welcomeAnim.value > 0f) {
                        welcomeAnim.animateTo(0f, tween(durationMillis = 250))
                    } else {
                        welcomeAnim.snapTo(0f)
                    }
                }
                DotMatrixBackground(
                    Modifier.matchParentSize().graphicsLayer { alpha = welcomeAnim.value },
                    DevEcoTheme.muted,
                )
                Column(
                    Modifier.fillMaxSize().offset(
                        y = if (centerComposerOnWelcome) -WELCOME_VERTICAL_OFFSET * welcomeAnim.value else 0.dp,
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Column weight must stay > 0 (it throws at 0); a vanishing
                    // share still collapses the element to a sub-pixel height.
                    Spacer(
                        Modifier.fillMaxWidth().weight(
                            (if (centerComposerOnWelcome) welcomeAnim.value else 0f).coerceAtLeast(0.001f),
                        ),
                    )
                    if (centerComposerOnWelcome) {
                        Box(
                            Modifier
                                .offset(y = -WELCOME_HERO_OFFSET * welcomeAnim.value)
                                .graphicsLayer { alpha = welcomeAnim.value }
                                .clipToBounds()
                                .layout { measurable, constraints ->
                                    // Collapse the reserved height with the animation; the
                                    // text stays full-size and fades out, clipped from below.
                                    val placeable = measurable.measure(constraints)
                                    layout(
                                        placeable.width,
                                        (placeable.height * welcomeAnim.value).roundToInt(),
                                    ) { placeable.place(0, 0) }
                                },
                        ) {
                            if (welcomeHero != null) welcomeHero(Modifier.padding(bottom = 32.dp))
                            else SessionWelcomeHeroText(Modifier.padding(bottom = 32.dp))
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(
                                (if (centerComposerOnWelcome) {
                                    1f - welcomeAnim.value
                                } else {
                                    1f
                                }).coerceAtLeast(0.001f),
                            ),
                    ) {
                            ConversationSelectionHost(
                                sessionKey = controller.conversationThread,
                                listState = listState,
                                rows = rows,
                                expandedTools = controller.expandedTools,
                                expandedThoughts = controller.expandedThoughts,
                                defaultExpandedProcesses = defaultExpandedProcesses,
                                detailsExpanded = markdownDetailsExpansion,
                                commands = controller.commands,
                                subtaskCommandNames = controller.subtaskCommandNames,
                                cardInputs = cardInputs,
                                autoScrolling = autoScrolling,
                                onSelectionActiveChanged = { selectionActive = it },
                            ) {
                                MessageList(
                                    projectBasePath = project.basePath,
                                    groups = groups,
                                    suggestedPrompts = suggestedPrompts,
                                    onSuggestionHover = { hoveredSuggestion = it },
                                    onSuggestionSelect = { prompt ->
                                        hoveredSuggestion = null
                                        pendingSuggestion = prompt
                                    },
                                    rows = rows,
                                    activeActivityFallbacks = activeActivityFallbacks,
                                    activeTurnStartIndex = activeTurnStartIndex,
                                    anchors = anchors,
                                    anchorItemsById = anchorItemsById,
                                    listState = listState,
                                    card = card,
                                    muted = muted,
                                    accent = accent,
                                    conversationBackground = conversationBackground,
                                    controller = controller,
                                    onOpenFile = onOpenFile,
                                    onContentLayoutChanged = { contentLayoutVersion++ },
                                    onFollowTailChanged = { followTail = it },
                                    autoScrolling = autoScrolling,
                                    scope = scope,
                                    promptByAnchor = promptByAnchor,
                                    promptOrdinalById = promptOrdinalById,
                                    turnChangesByPromptOrdinal = turnChangesByPromptOrdinal,
                                    turnChangesExpanded = turnChangesExpanded,
                                    completionBanners = completionBanners,
                                    turnSummarySlots = summarySlots,
                                    onOpenPanelView = onOpenPanelView,
                                    onOpenUrl = onOpenUrl,
                                    promptBookmarks = promptBookmarks,
                                    onTogglePromptBookmark = ::togglePromptBookmark,
                                    groupBringIntoViewRequesters = groupBringIntoViewRequesters,
                                    allowMessageFork = allowMessageFork,
                                )
                            }
                            // Side chat keeps the composer anchored at the bottom and
                            // renders its identity hero as an overlay in the message
                            // area, so an empty conversation still has a welcome page
                            // without pushing the input into the middle.
                            if (!centerComposerOnWelcome) {
                                Box(
                                    Modifier.matchParentSize().graphicsLayer { alpha = welcomeAnim.value },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (welcomeHero != null) welcomeHero(Modifier.padding(bottom = 32.dp))
                                    else SessionWelcomeHeroText(Modifier.padding(bottom = 32.dp))
                                }
                            }
                            // Only a screen without the shared header (side chat,
                            // preview) renders the bar itself; the main chat shows
                            // it in the header, left of the panel entry buttons.
                            if (findState == null && find.visible) {
                                SessionFindBar(
                                    query = find.query,
                                    hasMatches = findMatches.isNotEmpty(),
                                    activeIndex = find.activeIndex,
                                    matchCount = find.matchCount,
                                    focusTick = find.focusTick,
                                    onQueryChange = { find.query = it },
                                    onPrevious = { stepFind(-1) },
                                    onNext = { stepFind(1) },
                                    onClose = ::closeFind,
                                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 12.dp).selectionExclusion(),
                                )
                            }
                            SessionVerticalScrollbar(
                                adapter = scrollbarAdapter,
                                canScroll = {
                                    listState.canScrollForward || listState.canScrollBackward
                                },
                                isScrolling = { listState.isScrollInProgress },
                                isInteracting = { scrollbarAdapter.scrollbarInteracting },
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .fillMaxHeight()
                                    .padding(end = 2.dp, bottom = 20.dp),
                            )
                            if (!welcomeMode) {
                                BottomGradientOverlay(Modifier.align(Alignment.BottomCenter), conversationBackground)
                            }
                            if (listState.canScrollForward) {
                                ScrollToBottomButton(
                                    modifier = Modifier.align(Alignment.BottomCenter),
                                    listState = listState,
                                    itemCount = rows.size,
                                    card = card,
                                    muted = muted,
                                    onFollowTailChanged = { followTail = it },
                                    autoScrolling = autoScrolling,
                                    scope = scope,
                                )
                            }
                    }
                    TodoDock(
                        items = controller.todoDockItems,
                        turnActive = controller.responding || controller.serverTurn,
                        onJumpToTool = { toolItemId ->
                            // Resolve in group space: the list indexes grouped items, and a
                            // flat messages index would land past the target (tool children
                            // collapse the list). Rows filtered out of the list (todo dock
                            // sources) simply have no jump target — do nothing rather than
                            // scroll somewhere unrelated.
                            val index = groups.indexOfFirst { group ->
                                group.parent.id == toolItemId || group.children.any { it.id == toolItemId }
                            }
                            if (index >= 0) jumpToGroup(index)
                        },
                    )
                    controller.questionInteractions.values
                        .firstOrNull { it.state == InteractionState.PENDING }
                        ?.let { question ->
                        ElicitationDialog(
                            question = question,
                            onSubmit = { answers -> controller.submitQuestion(question.id, answers) },
                            onDismiss = { controller.dismissElicitation() },
                        )
                    }
                    QueueNoticeBar(notice = controller.retryNotice)
                    // Same state source as the list and the aggregate block, so
                    // the banner count cannot drift from the pane.
                    val ownerThread = controller.conversationThread
                    val runningSubagents = ownerThread.subagentListItems()
                        .count { ownerThread.subagentDisplayState(it) == SubagentState.RUNNING }
                    if (runningSubagents > 0) {
                        SubagentRunningBanner(runningSubagents) {
                            onOpenPanelView(PanelTabType.SUBAGENTS, null)
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    QueuedPromptsPanel(
                        controller = controller,
                        muted = muted,
                        accent = accent,
                    )
                    SessionComposer(
                        controller = controller,
                        project = project,
                        background = inputBackground,
                        muted = muted,
                        accent = accent,
                        initialDraft = currentDraft,
                        onDraftChanged = onDraftChanged,
                        onOpenUrl = onOpenUrl,
                        onOpenFind = { find.open() },
                        focusRequestTick = composerFocusTick,
                        dragOverHighlight = dragOverHighlight,
                        suggestionPreview = hoveredSuggestion,
                        pendingSuggestion = pendingSuggestion,
                        onPendingSuggestionConsumed = { pendingSuggestion = null },
                    )
                    Spacer(
                        Modifier.fillMaxWidth().weight(
                            (if (centerComposerOnWelcome) welcomeAnim.value else 0f).coerceAtLeast(0.001f),
                        ),
                    )
                }
                    }
                }
                val showPromptRail = !rightPanelVisible ||
                    sessionWidth - PROMPT_RAIL_WIDTH >= PROMPT_RAIL_MIN_CONTENT_WIDTH
                if (showPromptRail) {
                    PromptPianoRail(
                        groups = groups,
                        currentPromptId = currentPromptId,
                        bookmarks = promptBookmarks,
                        onJump = { item ->
                            pinnedPromptId = item.messageId
                            jumpToGroup(item.groupIndex)
                        },
                        onToggleBookmark = ::togglePromptBookmark,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
            }
        }
            }
        }
    }
}

private fun Modifier.consumeUnhandledWheel(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            if (event.type != PointerEventType.Scroll) continue
            event.changes.forEach { change ->
                if (!change.isConsumed) change.consume()
            }
        }
    }
}

@Composable
private fun SessionViewportTrackingEffect(
    listState: LazyListState,
    rows: List<ConversationRow>,
    followTail: Boolean,
    onViewportChanged: (SessionViewportState) -> Unit,
) {
    val currentFollowTail by rememberUpdatedState(followTail)
    // rows is a new list instance on every change; capture the latest for the
    // long-lived collector instead of the launch-time copy.
    val currentRows by rememberUpdatedState(rows)
    LaunchedEffect(listState) {
        snapshotFlow {
            val index = listState.firstVisibleItemIndex
            val offset = listState.firstVisibleItemScrollOffset
            Triple(index, offset, currentRows.getOrNull(index)?.anchorMessageId)
        }
            .collect { (index, offset, anchorMessageId) ->
                // The list renders grouped (and filtered) items, so the list index
                // must be mapped through rows; a flat messages index would drift
                // whenever tool children or filtered placeholders collapse the list.
                onViewportChanged(
                    SessionViewportState(
                        anchorMessageId,
                        index,
                        offset,
                        currentFollowTail,
                    ),
                )
            }
    }
}

@Composable
private fun SessionFollowTailViewportEffect(
    listState: LazyListState,
    rows: List<ConversationRow>,
    followTail: Boolean,
    onViewportChanged: (SessionViewportState) -> Unit,
) {
    val currentRows by rememberUpdatedState(rows)
    LaunchedEffect(followTail) {
        onViewportChanged(
            SessionViewportState(
                currentRows.getOrNull(listState.firstVisibleItemIndex)?.anchorMessageId,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                followTail,
            ),
        )
    }
}

@Composable
private fun SessionScrollTrackingEffect(
    listState: LazyListState,
    autoScrolling: MutableState<Int>,
    onFollowTailChanged: (Boolean) -> Unit,
) {
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling && autoScrolling.value == 0) onFollowTailChanged(false)
        }
    }
}

@Composable
private fun SessionCanScrollForwardEffect(
    listState: LazyListState,
    autoScrolling: MutableState<Int>,
    restoringPosition: Boolean,
    onFollowTailChanged: (Boolean) -> Unit,
) {
    val currentRestoringPosition by rememberUpdatedState(restoringPosition)
    LaunchedEffect(listState) {
        // Combine canScrollForward and isScrollInProgress so the flow emits on either change.
        // followTail is only re-enabled when we're at the bottom AND the scroll has settled
        // (user released the drag). Without checking isScrollInProgress, dragging the scrollbar
        // at the bottom would immediately flip followTail back to true and cause a bounce.
        snapshotFlow { listState.canScrollForward to listState.isScrollInProgress }.collect { (canScroll, isScrolling) ->
            // A freshly rebuilt list reports canScrollForward=false until its content is
            // laid out; acting on that would spuriously re-enable follow-tail and override
            // the saved position restore, so stay muted until the restore has settled.
            if (currentRestoringPosition) return@collect
            if (!canScroll && !isScrolling && autoScrolling.value == 0) onFollowTailChanged(true)
        }
    }
}

@Composable
private fun SessionTailAutoScrollEffect(
    listState: LazyListState,
    messages: List<ConversationItem>,
    rows: List<ConversationRow>,
    followTail: Boolean,
    restoringPosition: Boolean,
    contentLayoutVersion: Int,
    autoScrolling: MutableState<Int>,
    selectionActive: Boolean,
    isScrollbarInteracting: () -> Boolean,
) {
    val currentFollowTail by rememberUpdatedState(followTail)
    val currentRestoringPosition by rememberUpdatedState(restoringPosition)
    val currentLayoutVersion by rememberUpdatedState(contentLayoutVersion)
    val currentSelectionActive by rememberUpdatedState(selectionActive)
    // Long-lived collector: keying the effect on streaming values cancels the pending scroll on every chunk.
    LaunchedEffect(listState, messages) {
        snapshotFlow { Triple(rows.size, messages.lastOrNull()?.text, currentLayoutVersion) }
            .collect {
                if (currentRestoringPosition || !currentFollowTail || messages.isEmpty() || currentSelectionActive) {
                    return@collect
                }
                // Never preempt an in-flight user scroll: taking over the scroll MutatorMutex
                // cancels the user's drag and the list bounces back on their next move. The
                // scrollbar-interaction flag covers the gaps between scrollbar drag events,
                // where isScrollInProgress is momentarily false.
                if (listState.isScrollInProgress || isScrollbarInteracting()) return@collect
                withFrameNanos { }
                if (listState.isScrollInProgress || isScrollbarInteracting()) return@collect
                autoScrolling.value += 1
                try {
                    listState.scrollToItem(rows.size)
                    // Hold one frame so the instant scroll's isScrollInProgress isn't mistaken for a user scroll.
                    withFrameNanos { }
                } catch (e: CancellationException) {
                    // A user drag or another programmatic scroll preempted this scroll
                    // through the scroll MutatorMutex; that cancels only the mutation,
                    // not this collector. Without this catch the exception would kill
                    // the collector permanently (its keys never change again) and
                    // follow-tail could only be revived by rebuilding the composition
                    // (e.g. a tab switch). Rethrow only when this effect's own job was
                    // cancelled, i.e. the composition was disposed.
                    if (!currentCoroutineContext().isActive) throw e
                } finally {
                    autoScrolling.value -= 1
                }
            }
    }
}

@Composable
private fun SessionRestorePositionEffect(
    listState: LazyListState,
    messages: List<ConversationItem>,
    rows: List<ConversationRow>,
    controllerReady: Boolean,
    loadInProgress: Boolean,
    restoredState: SessionViewState?,
    restoringPosition: Boolean,
    onRestoringPositionChanged: (Boolean) -> Unit,
    autoScrolling: MutableState<Int>,
) {
    LaunchedEffect(controllerReady, loadInProgress, messages.size) {
        val saved = restoredState
        if (!restoringPosition || saved == null || messages.isEmpty()) {
            return@LaunchedEffect
        }
        if (!controllerReady) {
            // Wait while a load is still running. Once the load attempt has ended
            // without the session ever becoming ready (backend load failed), nothing
            // will ever perform the restore — clear the flag so the follow-tail
            // effects are not muted forever.
            if (!loadInProgress) onRestoringPositionChanged(false)
            return@LaunchedEffect
        }
        withFrameNanos { }
        withFrameNanos { }
        autoScrolling.value += 1
        try {
            if (saved.followTail) {
                listState.scrollToItem(rows.size)
            } else {
                val position = resolveConversationRowPosition(
                    rows = rows,
                    anchorMessageId = saved.anchorMessageId,
                    fallbackIndex = saved.firstVisibleItemIndex,
                    fallbackOffset = saved.firstVisibleItemOffset,
                )
                listState.scrollToItem(position.rowIndex, position.offset)
            }
        } finally {
            onRestoringPositionChanged(false)
            autoScrolling.value -= 1
        }
    }
}

@Composable
private fun MessageList(
    projectBasePath: String?,
    groups: List<MessageGroup>,
    suggestedPrompts: List<String>,
    onSuggestionHover: (String?) -> Unit,
    onSuggestionSelect: (String) -> Unit,
    rows: List<ConversationRow>,
    activeActivityFallbacks: Map<String, Boolean>,
    activeTurnStartIndex: Int?,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
    listState: LazyListState,
    card: Color,
    muted: Color,
    accent: Color,
    conversationBackground: Color,
    controller: SessionController,
    onOpenFile: (ToolFileLocation) -> Unit,
    onContentLayoutChanged: () -> Unit,
    onFollowTailChanged: (Boolean) -> Unit,
    autoScrolling: MutableState<Int>,
    scope: CoroutineScope,
    promptByAnchor: Map<String, ConversationItem.User>,
    promptOrdinalById: Map<String, Int>,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot>,
    turnChangesExpanded: MutableMap<String, Boolean>,
    completionBanners: Map<Int, List<ConversationItem>>,
    turnSummarySlots: Map<Int, List<ConversationItem>>,
    onOpenPanelView: (PanelTabType, String?) -> Unit,
    onOpenUrl: (String) -> Unit,
    promptBookmarks: Set<String>,
    onTogglePromptBookmark: (String) -> Unit,
    groupBringIntoViewRequesters: MutableMap<String, BringIntoViewRequester>,
    allowMessageFork: Boolean,
) {
    // User-message hover overlays hang below their item's bounds; a lifted id draws
    // that item above its neighbors so the overlay isn't covered by the next message.
    val liftedOverlayIds = remember { mutableStateMapOf<String, Boolean>() }
    val ownerThread = controller.conversationThread

    val preserveScroll: ((() -> Unit) -> Unit) = { change ->
        val indexBefore = listState.firstVisibleItemIndex
        val offsetBefore = listState.firstVisibleItemScrollOffset
        onFollowTailChanged(false)
        autoScrolling.value += 1
        change()
        scope.launch {
            try {
                withFrameNanos { }
                val item = listState.layoutInfo.visibleItemsInfo.find { it.index == indexBefore }
                val clampedOffset = if (item != null && offsetBefore <= item.size) offsetBefore else 0
                listState.scrollToItem(indexBefore, clampedOffset)
                withFrameNanos { }
            } finally {
                autoScrolling.value -= 1
            }
        }
    }

    Box(Modifier.fillMaxSize().padding(bottom = 20.dp)) {
    LazyColumn(
        state = listState,
        // Reserve a 20dp empty band above the composer: the viewport clips
        // 20dp short so no message body ever renders into it; the list
        // scrollbar and the scroll-to-latest button inset by the same amount.
        modifier = Modifier.fillMaxSize().selectionOuterListViewport(),
        contentPadding = PaddingValues(bottom = 30.dp),
    ) {
        itemsIndexed(rows, key = { _, row -> row.id }) { rowIndex, row ->
            if (row is ConversationRow.Activity) {
                AgentActivityMessageRow(
                    row = row,
                    isFirstRow = rowIndex == 0,
                    ownerThread = ownerThread,
                    card = card,
                    muted = muted,
                    accent = accent,
                    conversationBackground = conversationBackground,
                    controller = controller,
                    onOpenFile = onOpenFile,
                    preserveScroll = preserveScroll,
                    onOpenUrl = onOpenUrl,
                    onOpenPanelView = onOpenPanelView,
                    completionBanners = completionBanners,
                    turnSummarySlots = turnSummarySlots,
                    groupBringIntoViewRequesters = groupBringIntoViewRequesters,
                    onContentLayoutChanged = onContentLayoutChanged,
                    inheritedExpanded = activeActivityFallbacks[row.id],
                )
                return@itemsIndexed
            }
            if (row is ConversationRow.Process) {
                AgentProcessMessageRow(
                    row = row,
                    isFirstRow = rowIndex == 0,
                    projectBasePath = projectBasePath,
                    anchors = anchors,
                    anchorItemsById = anchorItemsById,
                    ownerThread = ownerThread,
                    promptByAnchor = promptByAnchor,
                    promptOrdinalById = promptOrdinalById,
                    turnChangesByPromptOrdinal = turnChangesByPromptOrdinal,
                    turnChangesExpanded = turnChangesExpanded,
                    completionBanners = completionBanners,
                    turnSummarySlots = turnSummarySlots,
                    card = card,
                    muted = muted,
                    accent = accent,
                    conversationBackground = conversationBackground,
                    controller = controller,
                    onOpenFile = onOpenFile,
                    preserveScroll = preserveScroll,
                    onOpenUrl = onOpenUrl,
                    onOpenPanelView = onOpenPanelView,
                    liftedOverlayIds = liftedOverlayIds,
                    groupBringIntoViewRequesters = groupBringIntoViewRequesters,
                    onContentLayoutChanged = onContentLayoutChanged,
                    allowMessageFork = allowMessageFork,
                )
                return@itemsIndexed
            }
            val indexedGroup = row.groups.single()
            val group = indexedGroup.group
            val groupIndex = indexedGroup.index
            val isFirstGroup = rowIndex == 0
            val isLastGroup = rowIndex == rows.lastIndex
            val footerAgent = anchors.agentByAnchorId[group.parent.id]
                ?.let { agentId -> anchorItemsById[agentId] } as? ConversationItem.Assistant.Text
            val promptItem = promptByAnchor[group.parent.id]
            val changeSnapshot = promptItem?.id?.let(promptOrdinalById::get)?.let(turnChangesByPromptOrdinal::get)
            val terminalStatus = anchors.terminalStatusByAnchorId[group.parent.id]
            val showTurnFooter = terminalStatus != null ||
                footerAgent?.isComplete == true
            // Only in-turn nodes use the tight rhythm. USER bubbles and SYSTEM cards
            // take messageSpacingTop above and contribute no bottom inset, so the gap
            // below them is just the next node's own top inset.
            val isNode = group.parent is ConversationItem.Assistant.Thought ||
                group.parent is ToolItem ||
                group.parent is ConversationItem.Assistant.Text
            // Every non-TODO tool owns a visible row. Only a blank AGENT segment may
            // disappear, and its children are promoted so they cannot be swallowed.
            val parentRendersNothing by remember(group) {
                derivedStateOf {
                    val parent = group.parent
                    parent is ConversationItem.Assistant.Text && parent.text.isBlank()
                }
            }
            val promotedChildren by remember(group) {
                derivedStateOf {
                    if (parentRendersNothing) group.children else emptyList()
                }
            }
            val groupRendersNothing = parentRendersNothing && promotedChildren.isEmpty()

            // Check if parent is expanded (for showing children and tree lines)
            val isParentExpanded = when (group.parent) {
                is ConversationItem.Assistant.Thought -> controller.expandedThoughts[group.parent.id] ?: false
                is ToolItem -> controller.expandedTools[group.parent.id] ?: false
                else -> true
            }
            val separateChildren = if (group.parent is ConversationItem.Assistant.Thought) {
                emptyList()
            } else {
                group.children
            }
            val showsChildren = isParentExpanded && separateChildren.isNotEmpty()
            Box(
                Modifier.fillMaxWidth().onSizeChanged { onContentLayoutChanged() }
                    .zIndex(if (liftedOverlayIds[group.parent.id] == true) 1f else 0f)
                    .padding(
                        start = DevEcoTheme.messageHorizontalPadding.dp,
                        end = DevEcoTheme.messageHorizontalPadding.dp,
                        top = when {
                            isFirstGroup -> DevEcoTheme.firstMessageTop.dp
                            !isNode -> DevEcoTheme.messageSpacingTop.dp
                            groupRendersNothing -> 0.dp
                            else -> DevEcoTheme.turnNodeTop.dp
                        },
                        // The last child already carries the node inset, so an
                        // expanded group must not add a second one.
                        bottom = when {
                            // A stacked completion card carries its own 14dp
                            // tail; without this the group inset would add a
                            // second band before the next message.
                            completionBanners.containsKey(groupIndex) -> 0.dp
                            isNode && !showsChildren && !groupRendersNothing -> DevEcoTheme.nodePadding.dp
                            else -> 0.dp
                        },
                    ),
            ) {
                // Marks this row as the one the find bar sits on, so its
                // hits use the stronger "current hit" color.
                ProvideSessionFindItem(group.parent.id) {
                        Column {
                        // Turn duration sits at the start of the reply (like Codex),
                        // not in the footer: it is a property of the whole turn, and
                        // the footer only sees the last assistant text message.
                        val showTurnDuration = activeTurnStartIndex == null ||
                            groupIndex < activeTurnStartIndex
                        anchors.turnDurationByAnchorId[group.parent.id]
                            ?.takeIf { showTurnDuration }
                            ?.let { durationMs ->
                            if (durationMs > 0) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        // The group Box already applies messageHorizontalPadding; a
                                        // second inset here would push the label right of the reply body.
                                        .padding(bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = MyMessageBundle.message(
                                            "session.turn.duration.label",
                                            MessageTimeFormatter.formatDuration(durationMs),
                                        ),
                                        color = muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                        }
                        GroupBringIntoView(
                            parentId = group.parent.id,
                            requesters = groupBringIntoViewRequesters,
                        ) {
                            ConversationGroupBody(
                                group = group,
                                ownerThread = ownerThread,
                                card = card,
                                muted = muted,
                                accent = accent,
                                conversationBackground = conversationBackground,
                                expandedThoughts = controller.expandedThoughts,
                                expandedTools = controller.expandedTools,
                                onOpenFile = onOpenFile,
                                preserveScroll = preserveScroll,
                                onOpenUrl = onOpenUrl,
                                controller = controller,
                                onOverlayLift = { lifted -> liftedOverlayIds[group.parent.id] = lifted },
                                onOpenSubagentDetails = {
                                    onOpenPanelView(PanelTabType.SUBAGENTS, ownerThread.subagentChildId(it))
                                },
                            )
                        }
                        completionBanners[groupIndex]?.forEachIndexed { bannerIndex, bannerItem ->
                            val banners = completionBanners[groupIndex].orEmpty()
                            // First card keeps the 24dp breath after text (12dp
                            // after a module); stacked cards sit 12dp apart and
                            // the last one leaves 24dp to the next module.
                            val top = when {
                                bannerIndex > 0 -> 0
                                group.parent is ConversationItem.Assistant.Text ||
                                    group.parent is ConversationItem.User -> 24
                                else -> 12
                            }
                            val bottom = if (bannerIndex == banners.lastIndex) 14 else 12
                            SubagentCompletionCard(
                                item = bannerItem,
                                ordinal = ownerThread.subagentOrdinal(bannerItem),
                                onClick = {
                                    onOpenPanelView(PanelTabType.SUBAGENTS, ownerThread.subagentChildId(bannerItem))
                                },
                                modifier = Modifier.padding(top = top.dp, bottom = bottom.dp),
                            )
                        }
                        turnSummarySlots[groupIndex]?.let { members ->
                            SubagentSummaryRow(
                                ordinals = members.map { ownerThread.subagentOrdinal(it) },
                                onClick = {
                                    onOpenPanelView(PanelTabType.SUBAGENTS, null)
                                },
                                modifier = Modifier.padding(top = 20.dp),
                                selectionAnchorId = group.parent.id,
                            )
                        }
                        if (showTurnFooter) {
                            TurnFooter(
                                item = footerAgent,
                                controller = controller,
                                status = terminalStatus,
                                muted = muted,
                                // Tight 4dp: the footer hugs the turn's last
                                // content; right-aligned action rows (copy last
                                // code block) otherwise leave a blank full-width
                                // band above the footer actions. A coordination
                                // summary above keeps its own 20dp breathing room.
                                // The change card opts into +8dp so its border
                                // starts on the 12dp node rhythm (4+8); actions-only
                                // footers keep 4dp and the summary case keeps 20dp.
                                modifier = Modifier.padding(
                                    top = if (turnSummarySlots.containsKey(groupIndex)) {
                                        20.dp
                                    } else {
                                        4.dp
                                    },
                                ),
                                changeCardModifier = if (turnSummarySlots.containsKey(groupIndex)) {
                                    Modifier
                                } else {
                                    Modifier.padding(top = 8.dp)
                                },
                                turnChanges = changeSnapshot?.changes.orEmpty(),
                                basePath = projectBasePath,
                                onFork = if (allowMessageFork) {
                                    promptItem?.let {
                                        { controller.forkFromPrompt(it) }
                                    }
                                } else {
                                    null
                                },
                                onUndoChanges = promptItem?.takeIf {
                                    !changeSnapshot?.changes.isNullOrEmpty()
                                }?.let {
                                    {
                                        controller.undoTurnChanges(it, changeSnapshot?.changes.orEmpty())
                                    }
                                },
                                onRedoChanges = promptItem?.takeIf {
                                    changeSnapshot?.undone == true &&
                                        !changeSnapshot.changes.isNullOrEmpty()
                                }?.let {
                                    { controller.redoTurnChanges(it) }
                                },
                                undoInProgress = promptItem?.id?.let(controller.undoingTurnPromptIds::contains) == true,
                                redoInProgress = promptItem?.id?.let(controller.undoingTurnPromptIds::contains) == true,
                                turnChangeUndone = changeSnapshot?.undone == true,
                                turnChangeError = promptItem?.id?.let(controller.turnChangeErrors::get),
                                onOpenChanges = { path -> onOpenPanelView(PanelTabType.CHANGES, path) },
                                onOpenUrl = onOpenUrl,
                                turnChangesExpanded = promptItem?.id?.let(turnChangesExpanded::get) == true,
                                onToggleTurnChangesExpanded = promptItem?.id?.let { id ->
                                    {
                                        turnChangesExpanded[id] =
                                            turnChangesExpanded[id] != true
                                    }
                                },
                                selectionAnchorId = group.parent.id,
                            )
                        }
                    }
                    }
            }
        }
        if (controller.responding || controller.serverTurn) {
            item(key = "loading-indicator") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = DevEcoTheme.messageHorizontalPadding.dp,
                            end = DevEcoTheme.messageHorizontalPadding.dp,
                            top = DevEcoTheme.messageSpacingTop.dp,
                            bottom = DevEcoTheme.messageSpacingBottom.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OrbitingLoadingIndicator(
                        modifier = Modifier.size(DevEcoTheme.loadingIndicatorSize.dp),
                        ringColor = DevEcoTheme.loadingIndicatorColor,
                        ballColor = DevEcoTheme.loadingIndicatorColor,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        MyMessageBundle.message(
                            if (controller.stopping) "session.status.stopping"
                            else "session.status.responding",
                        ),
                        color = DevEcoTheme.loadingIndicatorColor,
                        fontSize = DevEcoTheme.loadingTextSize.sp,
                    )
                }
            }
        }
        if (suggestedPrompts.isNotEmpty()) {
            item(key = "suggested-prompts") {
                SuggestedPrompts(
                    prompts = suggestedPrompts,
                    onSelect = onSuggestionSelect,
                    onHoverChange = onSuggestionHover,
                )
            }
        }
        item(key = "conversation-bottom-anchor") {
            Spacer(Modifier.fillMaxWidth().height(1.dp))
        }
    }
    }
}

private fun isTodoDockSource(item: ConversationItem): Boolean =
    isTodoTool(item) && parseTodoDockItems(item.toolCall()?.rawInput(), item.id).isNotEmpty()

@Composable
private fun QueueNoticeBar(notice: String?) {
    if (notice.isNullOrBlank()) return
    val bg = DevEcoTheme.permissionRequestBg
    val border = DevEcoTheme.permissionRequestBorder
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(DevEcoTheme.systemCardRadius.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(DevEcoTheme.systemCardRadius.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            key = DevEcoIcons.iconKey("migration-info"),
            contentDescription = null,
            modifier = Modifier.size(14.dp).padding(top = 2.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = notice,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = DevEcoTheme.foreground,
            softWrap = true,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun BottomGradientOverlay(modifier: Modifier, background: Color) {
    Box(
        modifier.fillMaxWidth().height(18.dp)
            .background(Brush.verticalGradient(listOf(Color.Transparent, background))),
    )
}

@Composable
private fun ScrollToBottomButton(
    modifier: Modifier,
    listState: LazyListState,
    itemCount: Int,
    card: Color,
    muted: Color,
    onFollowTailChanged: (Boolean) -> Unit,
    autoScrolling: MutableState<Int>,
    scope: CoroutineScope,
) {
    Box(
        modifier.padding(bottom = 20.dp).size(28.dp)
            .selectionExclusion()
            .clip(CircleShape).background(card)
            .border(1.dp, muted.copy(alpha = 0.35f), CircleShape)
            .clickable {
                onFollowTailChanged(true)
                scope.launch {
                    autoScrolling.value += 1
                    try {
                        listState.animateScrollToItem(itemCount)
                    } finally {
                        autoScrolling.value -= 1
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            key = AllIconsKeys.General.ChevronDown,
            contentDescription = "Scroll to latest message",
            modifier = Modifier.size(12.dp),
        )
    }
}

// Frame-stepped delay loop: discrete writes ~27 times per second in 15° steps
// keep the Compose surface quiet between steps on the IntelliJ EDT.
private const val ORBIT_CYCLE_MILLIS = 900L
private const val ORBIT_FRAMES = 24

@Composable
internal fun OrbitingLoadingIndicator(
    modifier: Modifier = Modifier,
    ringColor: Color = Color(0x6C707E),
    ballColor: Color = Color(0x6C707E),
) {
    val frame = remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(ORBIT_CYCLE_MILLIS / ORBIT_FRAMES)
            frame.intValue = (frame.intValue + 1) % ORBIT_FRAMES
        }
    }

    // Start at 135° (bottom-left), advance counter-clockwise toward top-right
    val angleDeg = 135.0 - frame.intValue * (360.0 / ORBIT_FRAMES)
    val angleRad = Math.toRadians(angleDeg)

    Canvas(modifier = modifier) {
        val canvasWidth = size.width
        val center = Offset(canvasWidth / 2f, size.height / 2f)
        val radius = (canvasWidth / 2f) * 0.75f
        val strokeWidth = canvasWidth * 0.12f
        val baseBallRadius = strokeWidth * 1.2f
        val orbitRadius = radius + strokeWidth / 2f + baseBallRadius

        // Tilted elliptical orbit: compress Y for perspective, then rotate -25°
        val perspectiveY = 0.35f
        val tiltRad = Math.toRadians(-25.0)
        val rotCos = Math.cos(tiltRad)
        val rotSin = Math.sin(tiltRad)

        fun orbitPos(angle: Double): Offset {
            val ex = Math.cos(angle)
            val ey = Math.sin(angle) * perspectiveY
            return Offset(
                center.x + (orbitRadius * (ex * rotCos - ey * rotSin)).toFloat(),
                center.y + (orbitRadius * (ex * rotSin + ey * rotCos)).toFloat(),
            )
        }

        fun ballScale(angle: Double): Float = (1.0 + 0.5 * Math.sin(angle)).toFloat()

        val ballPos = orbitPos(angleRad)
        val ballRadius = baseBallRadius * ballScale(angleRad)

        // Far side (sin < 0 = upper half): ball goes behind ring; near side: in front
        val isBehind = Math.sin(angleRad) < 0

        val trailCount = 8
        val trailStepRad = Math.toRadians(10.5)

        if (isBehind) {
            // Far side: trail and ball behind the ring
            for (i in trailCount downTo 1) {
                val tAngle = angleRad + i * trailStepRad
                if (Math.sin(tAngle) < 0) {
                    val tPos = orbitPos(tAngle)
                    val ratio = i.toFloat() / trailCount
                    drawCircle(
                        color = ballColor.copy(alpha = (1f - ratio) * 0.3f),
                        radius = baseBallRadius * ballScale(tAngle) * (1f - ratio * 0.6f),
                        center = tPos,
                    )
                }
            }
            drawCircle(
                color = ballColor.copy(alpha = 0.4f),
                radius = ballRadius * 0.6f,
                center = ballPos,
            )
            drawCircle(
                color = ringColor,
                radius = radius,
                center = center,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
        } else {
            // Near side: ring first, then trail and ball in front
            drawCircle(
                color = ringColor,
                radius = radius,
                center = center,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
            for (i in trailCount downTo 1) {
                val tAngle = angleRad + i * trailStepRad
                if (Math.sin(tAngle) >= 0) {
                    val tPos = orbitPos(tAngle)
                    val ratio = i.toFloat() / trailCount
                    drawCircle(
                        color = ballColor.copy(alpha = (1f - ratio) * 0.4f),
                        radius = baseBallRadius * ballScale(tAngle) * (1f - ratio * 0.6f),
                        center = tPos,
                    )
                }
            }
            drawCircle(
                color = ballColor,
                radius = ballRadius,
                center = ballPos,
            )
        }
    }
}
