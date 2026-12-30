package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.util.clickable
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import kotlin.math.roundToInt

internal const val RANGE_MENU_WIDTH = 176
private const val RANGE_MENU_ROW_HEIGHT = 28
private const val RANGE_MENU_VERTICAL_PADDING = 8
private const val RANGE_MENU_SEPARATORS = 2
private const val RANGE_MENU_GAP = 4
private const val COMMIT_PANE_WIDTH = 280
private const val COMMIT_HEADER_HEIGHT = 26
private const val FOLLOW_HEAD_ROW_HEIGHT = 34
private const val COMMIT_ROW_HEIGHT = 42
private const val COMMIT_MESSAGE_HEIGHT = 32
private const val MAX_VISIBLE_COMMITS = 6
private const val COMMIT_LIST_MAX_HEIGHT = FOLLOW_HEAD_ROW_HEIGHT + MAX_VISIBLE_COMMITS * COMMIT_ROW_HEIGHT
private const val HOVER_OPEN_DELAY_MS = 120L
private const val HOVER_CLOSE_DELAY_MS = 220L

internal fun changesRangeMenuHeight(): Int =
    ChangesFilter.entries.size * RANGE_MENU_ROW_HEIGHT +
        RANGE_MENU_SEPARATORS + RANGE_MENU_VERTICAL_PADDING

private fun changesCommitPaneHeight(controller: ChangesVcsController): Int {
    val commitCount = controller.commits.size
    val messageVisible =
        if (commitCount == 0) {
            controller.commitsLoading || controller.commitsFailed || controller.commitsLoaded
        } else {
            controller.commitsLoading || controller.commitsFailed
        }
    val contentHeight =
        FOLLOW_HEAD_ROW_HEIGHT +
            commitCount * COMMIT_ROW_HEIGHT +
            if (messageVisible) COMMIT_MESSAGE_HEIGHT else 0
    return COMMIT_HEADER_HEIGHT + contentHeight.coerceAtMost(COMMIT_LIST_MAX_HEIGHT)
}

/** State shared by the range-menu popup and the commit-list popup. */
private class ChangesRangeMenuState {
    var expanded by mutableStateOf(false)
    var pinnedOpen by mutableStateOf(false)
    var commitRowHovered by mutableStateOf(false)
    var commitPaneHovered by mutableStateOf(false)
    var highlight by mutableStateOf(0)
}

/**
 * Range selector: the current range on the left, its total additions/deletions
 * on the right. "Committed" opens a separate commit-list popup beside the menu
 * so each card lives in its own window and gets its own native border.
 */
@Composable
internal fun ChangesRangeBar(
    store: PanelDataStore,
    tabId: String,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    val host = LocalPanelSwingHost.current
    val density = LocalDensity.current
    var anchor by remember { mutableStateOf<Rect?>(null) }
    var popup by remember { mutableStateOf<JBPopup?>(null) }
    var commitPopup by remember { mutableStateOf<JBPopup?>(null) }
    var hovered by remember { mutableStateOf(false) }
    val changes = store.changes
    val additions = remember(changes) { changes.sumOf { it.additions.coerceAtLeast(0) } }
    val deletions = remember(changes) { changes.sumOf { it.deletions.coerceAtLeast(0) } }
    val countsComplete = remember(changes) { changeCountsComplete(changes) }

    fun closeCommitPopup() {
        val current = commitPopup
        commitPopup = null
        current?.cancel()
    }

    fun closeMenu() {
        closeCommitPopup()
        val current = popup
        popup = null
        current?.cancel()
    }

    fun pickFilter(option: ChangesFilter) {
        store.selectScope(tabId, option, store.vcsPicker.selection(tabId))
        onTabState { it.copy(changesFilter = option) }
    }

    fun pickCommit(choice: CommitChoice) {
        store.selectCommit(tabId, choice)
        onTabState { it.copy(changesFilter = ChangesFilter.COMMITTED) }
    }

    fun openMenu() {
        val hostComponent = host ?: return
        val anchorBounds = anchor ?: return
        val screen = screenBoundsInHost(hostComponent) ?: return
        val anchorRect = logicalAnchor(anchorBounds, density.density)
        val menuHeight = changesRangeMenuHeight()
        val collapsed = pickerPopupBounds(anchorRect, screen, RANGE_MENU_WIDTH, menuHeight)
        fun expandedLayout(commitPaneHeight: Int): RangePopupRects =
            splitRangePopupRects(
                combined =
                    pickerPopupBounds(
                        anchor = anchorRect,
                        container = screen,
                        menuWidth = RANGE_MENU_WIDTH,
                        menuHeight = menuHeight,
                        submenuWidth = COMMIT_PANE_WIDTH + RANGE_MENU_GAP,
                        submenuHeight = commitPaneHeight,
                    ),
                menuWidth = RANGE_MENU_WIDTH,
                menuHeight = menuHeight,
                commitHeight = commitPaneHeight,
                gap = RANGE_MENU_GAP,
            )
        closeMenu()
        val state = ChangesRangeMenuState()
        lateinit var created: JBPopup

        fun showCommitPopup(layout: RangePopupRects) {
            if (commitPopup != null || layout.commit.width <= 0) return
            lateinit var commit: JBPopup
            commit =
                showPanelPopup(
                    hostComponent,
                    layout.commit,
                    focusable = false,
                    onCancelKey = { closeMenu() },
                ) {
                    ChangesCommitPopupContent(
                        store = store,
                        tabState = tabState,
                        state = state,
                        onPickCommit = { choice ->
                            pickCommit(choice)
                            closeMenu()
                        },
                    )
                }
            commit.addListener(
                object : JBPopupListener {
                    override fun onClosed(event: LightweightWindowEvent) {
                        if (commitPopup === commit) commitPopup = null
                        if (state.expanded) state.expanded = false
                        state.pinnedOpen = false
                        state.commitPaneHovered = false
                    }
                },
            )
            commitPopup = commit
        }

        created =
            showPanelPopup(hostComponent, collapsed.toRectangle()) {
                ChangesRangeMenuContent(
                    store = store,
                    tabState = tabState,
                    state = state,
                    onPickFilter = { option ->
                        pickFilter(option)
                        closeMenu()
                    },
                    onPickCommit = { choice ->
                        pickCommit(choice)
                        closeMenu()
                    },
                    onExpandedChange = { open, commitPaneHeight ->
                        if (popup === created && !created.isDisposed) {
                            if (open) {
                                val layout = expandedLayout(commitPaneHeight)
                                updatePanelPopupBounds(created, hostComponent, layout.menu)
                                val currentCommit = commitPopup
                                if (currentCommit == null) {
                                    showCommitPopup(layout)
                                } else if (!currentCommit.isDisposed) {
                                    updatePanelPopupBounds(currentCommit, hostComponent, layout.commit)
                                }
                            } else {
                                updatePanelPopupBounds(created, hostComponent, collapsed.toRectangle())
                                closeCommitPopup()
                            }
                        }
                    },
                    onDismiss = { closeMenu() },
                )
            }
        created.addListener(
            object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) {
                    if (popup === created) popup = null
                    if (commitPopup != null) closeCommitPopup()
                }
            },
        )
        popup = created
    }

    DisposableEffect(Unit) {
        onDispose {
            commitPopup?.cancel()
            popup?.cancel()
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.onGloballyPositioned { anchor = it.boundsInWindow() }) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(if (hovered) DevEcoTheme.hover else panelBackground)
                    .hoverable { hovered = it }
                    .padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        // Never disabled: an unavailable range must stay switchable,
                        // otherwise the user would be trapped in it.
                        .clickable { openMenu() }
                        .padding(start = 10.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tabState.changesFilter.title, color = DevEcoTheme.foreground, fontSize = 12.sp)
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        key = AllIconsKeys.General.ArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(10.dp),
                        tint = DevEcoTheme.muted,
                    )
                    Spacer(Modifier.weight(1f))
                    if (store.changesLoading && changes.isEmpty()) {
                        Text(
                            MyMessageBundle.message("panel.changes.loading"),
                            color = DevEcoTheme.muted,
                            fontSize = 11.sp,
                        )
                    } else if (changes.isNotEmpty() && store.changeCountsLoading) {
                        Text(
                            MyMessageBundle.message("panel.changes.counting"),
                            color = DevEcoTheme.muted,
                            fontSize = 11.sp,
                        )
                    } else if (changes.isNotEmpty()) {
                        DiffCounts(additions, deletions)
                        if (!countsComplete) {
                            Spacer(Modifier.width(4.dp))
                            Text(
                                MyMessageBundle.message("panel.changes.partialCounts"),
                                color = DevEcoTheme.muted,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(4.dp))
                PanelAction(
                    icon = AllIconsKeys.Actions.Refresh,
                    tooltip = MyMessageBundle.message("panel.changes.refresh"),
                ) { store.refreshChanges(force = true) }
            }
        }
        VcsRangeContext(store, tabId, tabState, onTabState)
    }
}

/**
 * Content of the range-menu popup. It owns the hover timers, keyboard focus
 * and expansion reporting; the commit list is a sibling popup that never
 * takes keyboard focus away from this window.
 */
@Composable
private fun ChangesRangeMenuContent(
    store: PanelDataStore,
    tabState: PanelTabState,
    state: ChangesRangeMenuState,
    onPickFilter: (ChangesFilter) -> Unit,
    onPickCommit: (CommitChoice) -> Unit,
    onExpandedChange: (Boolean, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val commitPaneHeight = changesCommitPaneHeight(store.vcsPicker)
    val commits = store.vcsPicker.commits
    var reportedExpanded by remember { mutableStateOf(false) }
    var reportedCommitPaneHeight by remember { mutableStateOf(0) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(state.expanded) {
        if (state.expanded) {
            store.vcsPicker.loadCommits(reset = true)
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
        } else {
            state.pinnedOpen = false
            state.highlight = 0
        }
    }
    LaunchedEffect(state.commitRowHovered) {
        if (state.commitRowHovered) {
            delay(HOVER_OPEN_DELAY_MS)
            state.expanded = true
        }
    }
    LaunchedEffect(state.expanded, state.pinnedOpen, state.commitRowHovered, state.commitPaneHovered) {
        if (state.expanded && !state.pinnedOpen && !state.commitRowHovered && !state.commitPaneHovered) {
            delay(HOVER_CLOSE_DELAY_MS)
            if (!state.pinnedOpen && !state.commitRowHovered && !state.commitPaneHovered) state.expanded = false
        }
    }
    LaunchedEffect(state.expanded, commitPaneHeight) {
        val height = if (state.expanded) commitPaneHeight else 0
        if (state.expanded != reportedExpanded || height != reportedCommitPaneHeight) {
            reportedExpanded = state.expanded
            reportedCommitPaneHeight = height
            onExpandedChange(state.expanded, height)
        }
    }

    fun pickHighlighted() {
        if (state.highlight == 0) {
            onPickCommit(CommitChoice.FollowHead)
        } else {
            commits.getOrNull(state.highlight - 1)?.let { commit ->
                onPickCommit(CommitChoice.Pinned(commit.oid, commit.shortOid, commit.subject))
            }
        }
    }

    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .fillMaxSize()
            .clip(shape)
            .background(DevEcoTheme.popupBackground)
            .border(1.dp, DevEcoTheme.popupBorder, shape)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (!state.expanded) {
                    if (event.key == Key.Escape) {
                        onDismiss()
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                when (event.key) {
                    Key.DirectionDown -> {
                        state.pinnedOpen = true
                        state.highlight = (state.highlight + 1).coerceAtMost(commits.size)
                        true
                    }
                    Key.DirectionUp -> {
                        state.pinnedOpen = true
                        state.highlight = (state.highlight - 1).coerceAtLeast(0)
                        true
                    }
                    Key.Enter, Key.NumPadEnter -> {
                        state.pinnedOpen = true
                        pickHighlighted()
                        true
                    }
                    Key.Escape -> {
                        onDismiss()
                        true
                    }
                    else -> false
                }
            },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(vertical = 4.dp),
        ) {
            ChangesFilter.entries.forEach { option ->
                ChangesRangeItem(
                    option = option,
                    selected = option == tabState.changesFilter,
                    showSubmenuHint = option == ChangesFilter.COMMITTED,
                    onHover = { hovered ->
                        if (option == ChangesFilter.COMMITTED) {
                            state.commitRowHovered = hovered
                        } else if (hovered) {
                            state.pinnedOpen = false
                            state.commitRowHovered = false
                            state.expanded = false
                        }
                    },
                ) {
                    if (option == ChangesFilter.COMMITTED) {
                        state.pinnedOpen = true
                        state.expanded = true
                        onExpandedChange(true, commitPaneHeight)
                    } else {
                        onPickFilter(option)
                    }
                }
                // Same grouping as the reference menu: the turn range
                // alone, the worktree states, then the history states.
                if (option == ChangesFilter.LAST_TURN || option == ChangesFilter.STAGED) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(DevEcoTheme.popupBorder))
                }
            }
        }
    }
}

/**
 * Content of the commit-list popup: the commit card in its own non-activating
 * window, so its native border hugs the card.
 */
@Composable
private fun ChangesCommitPopupContent(
    store: PanelDataStore,
    tabState: PanelTabState,
    state: ChangesRangeMenuState,
    onPickCommit: (CommitChoice) -> Unit,
) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .fillMaxSize()
            .clip(shape)
            .background(DevEcoTheme.popupBackground)
            .border(1.dp, DevEcoTheme.popupBorder, shape),
    ) {
        CommitListPane(
            store = store,
            commitScopeActive = tabState.changesFilter == ChangesFilter.COMMITTED,
            highlight = state.highlight,
            onPickCommit = onPickCommit,
            onHover = { state.commitPaneHovered = it },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * One range row. Every range stays clickable in every project: a range with
 * nothing to show lists nothing (the reference menu marks the selection with a
 * check instead of disabling the others).
 */
@Composable
private fun ChangesRangeItem(
    option: ChangesFilter,
    selected: Boolean,
    showSubmenuHint: Boolean = false,
    onHover: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .background(
                when {
                    selected -> DevEcoTheme.previewedFileBg
                    hovered -> DevEcoTheme.hover
                    else -> Color.Transparent
                },
            )
            .hoverable {
                hovered = it
                onHover(it)
            }
            .clickable(onClick = onClick)
            .height(RANGE_MENU_ROW_HEIGHT.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                option.title,
                color = if (selected) DevEcoTheme.previewedFileFg else DevEcoTheme.foreground,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (selected) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    key = RangeCheckIconKey,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = DevEcoTheme.previewedFileFg,
                )
            }
        }
        if (showSubmenuHint) {
            Spacer(Modifier.width(6.dp))
            Icon(
                key = AllIconsKeys.General.ArrowRight,
                contentDescription = null,
                modifier = Modifier.size(10.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
}

/** Same check the message actions use, so a menu selection reads identically. */
internal val RangeCheckIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)

/**
 * Commits reachable from HEAD, newest first, with "follow HEAD" on top. Wheel
 * scrolling only scrolls; click or Enter applies a commit. Paging is anchored
 * to the head OID in the store, so a new commit restarts the list instead of
 * mixing two histories.
 */
@Composable
private fun CommitListPane(
    store: PanelDataStore,
    commitScopeActive: Boolean,
    highlight: Int,
    onPickCommit: (CommitChoice) -> Unit,
    onHover: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val picker = store.vcsPicker
    val commits = picker.commits
    val selection = store.activeSelection
    val listState = rememberLazyListState()
    val selectedPinnedOid = (selection.commit as? CommitChoice.Pinned)?.oid

    LaunchedEffect(highlight) {
        runCatching { listState.animateScrollToItem(highlight.coerceAtLeast(0)) }
    }
    val nearEnd by remember(commits) {
        derivedStateOf {
            val visible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            commits.isNotEmpty() && visible >= commits.size - 1
        }
    }
    LaunchedEffect(nearEnd) {
        if (nearEnd) picker.loadCommits(reset = false)
    }

    Column(
        modifier
            .hoverable { onHover(it) },
    ) {
        Box(
            Modifier.fillMaxWidth().height(COMMIT_HEADER_HEIGHT.dp).padding(start = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                MyMessageBundle.message("panel.changes.commits.title"),
                color = DevEcoTheme.muted,
                fontSize = 10.sp,
            )
        }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                item(key = "follow-head") {
                    FollowHeadRow(
                        selected = commitScopeActive && selection.commit == CommitChoice.FollowHead,
                        highlighted = highlight == 0,
                    ) { onPickCommit(CommitChoice.FollowHead) }
                }
                itemsIndexed(commits, key = { _, commit -> commit.oid }) { position, commit ->
                    val index = position + 1
                    CommitRow(
                        commit = commit,
                        selected = commitScopeActive && commit.oid == selectedPinnedOid,
                        highlighted = highlight == index,
                    ) {
                        onPickCommit(CommitChoice.Pinned(commit.oid, commit.shortOid, commit.subject))
                    }
                }
                if (commits.isEmpty() && picker.commitsLoading) {
                    item(key = "loading") { CommitMessage(MyMessageBundle.message("panel.changes.loading")) }
                }
                if (commits.isEmpty() && !picker.commitsLoading && picker.commitsFailed) {
                    item(key = "failed") {
                        CommitMessage(MyMessageBundle.message("panel.changes.commits.failed")) {
                            picker.loadCommits(reset = true)
                        }
                    }
                }
                if (commits.isEmpty() && !picker.commitsLoading && !picker.commitsFailed && picker.commitsLoaded) {
                    item(key = "empty") { CommitMessage(MyMessageBundle.message("panel.changes.commits.empty")) }
                }
                if (commits.isNotEmpty() && picker.commitsLoading) {
                    item(key = "loading-more") { CommitMessage(MyMessageBundle.message("panel.changes.loading")) }
                }
                if (commits.isNotEmpty() && picker.commitsFailed && !picker.commitsLoading) {
                    item(key = "failed-more") {
                        CommitMessage(MyMessageBundle.message("panel.changes.commits.failed")) {
                            picker.loadCommits(reset = false)
                        }
                    }
                }
            }
            val layout = listState.layoutInfo
            if (layout.visibleItemsInfo.isNotEmpty() && layout.totalItemsCount > layout.visibleItemsInfo.size) {
                PanelVerticalScrollbar(
                    listState = listState,
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun FollowHeadRow(selected: Boolean, highlighted: Boolean, onClick: () -> Unit) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .height(FOLLOW_HEAD_ROW_HEIGHT.dp)
            .background(rowBackground(selected, hovered, highlighted))
            .hoverable { hovered = it }
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(14.dp), contentAlignment = Alignment.CenterStart) {
            if (selected) {
                Icon(
                    key = RangeCheckIconKey,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = DevEcoTheme.previewedFileFg,
                )
            }
        }
        Text(
            MyMessageBundle.message("panel.changes.commits.followHead"),
            color = if (selected) DevEcoTheme.previewedFileFg else DevEcoTheme.foreground,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun CommitRow(
    commit: DevEcoHttpApi.VcsCommitSummary,
    selected: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .height(COMMIT_ROW_HEIGHT.dp)
            .background(rowBackground(selected, hovered, highlighted))
            .hoverable { hovered = it }
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(14.dp), contentAlignment = Alignment.CenterStart) {
                if (selected) {
                    Icon(
                        key = RangeCheckIconKey,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = DevEcoTheme.previewedFileFg,
                    )
                }
            }
            Text(
                commit.subject.ifBlank { MyMessageBundle.message("panel.changes.commits.noSubject") },
                color = if (selected) DevEcoTheme.previewedFileFg else DevEcoTheme.foreground,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(14.dp))
            Text(commit.shortOid, color = DevEcoTheme.muted, fontSize = 10.sp, maxLines = 1)
            Spacer(Modifier.width(6.dp))
            Text(
                commit.author,
                color = DevEcoTheme.muted,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun rowBackground(selected: Boolean, hovered: Boolean, highlighted: Boolean): Color =
    when {
        selected -> DevEcoTheme.previewedFileBg
        hovered || highlighted -> DevEcoTheme.hover
        else -> Color.Transparent
    }

@Composable
private fun CommitMessage(text: String, onRetry: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().height(COMMIT_MESSAGE_HEIGHT.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = DevEcoTheme.muted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onRetry != null) {
            PanelTextButton(MyMessageBundle.message("panel.changes.retry"), onClick = onRetry)
        }
    }
}
