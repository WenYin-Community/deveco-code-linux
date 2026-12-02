package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffContext
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.simple.SimpleDiffViewer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.composer.DropdownPositionProvider
import org.deveco.code.session.ui.messages.FileIcon
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Changes view (§9): file list on the left, two-column diff on the right. The
 * diff itself is the platform [SimpleDiffViewer], so line numbers, syntax
 * highlighting and synced scrolling still come from the IDE. The viewer chrome
 * (toolbar, file header and content titles) is intentionally omitted to match
 * the compact changes-page layout.
 */
@Composable
internal fun ChangesView(
    project: Project,
    store: PanelDataStore,
    tabId: String,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    // The range lives in the persisted tab state; the store only mirrors it.
    LaunchedEffect(tabState.changesFilter) { store.selectFilter(tabState.changesFilter) }
    Column(Modifier.fillMaxSize()) {
        ChangesRangeBar(store, tabState, onTabState)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            ChangesContent(project, store, tabId, tabState, onTabState)
        }
    }
}

/**
 * Range selector, mirroring the reference implementation: the current range on
 * the left, the range's total additions/deletions on the right. Only the selected
 * range is fetched, so the menu never multiplies the diff reads.
 */
@Composable
private fun ChangesRangeBar(
    store: PanelDataStore,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var hovered by remember { mutableStateOf(false) }
    val changes = store.changes
    val additions = remember(changes) { changes.sumOf { it.additions.coerceAtLeast(0) } }
    val deletions = remember(changes) { changes.sumOf { it.deletions.coerceAtLeast(0) } }
    Column(Modifier.fillMaxWidth()) {
        Box {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(if (hovered) DevEcoTheme.hover else panelBackground)
                    .hoverable { hovered = it }
                    // Never disabled: an unavailable range must stay switchable,
                    // otherwise the user would be trapped in it.
                    .clickable { expanded = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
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
                    Text(MyMessageBundle.message("panel.changes.loading"), color = DevEcoTheme.muted, fontSize = 11.sp)
                } else if (changes.isNotEmpty()) {
                    DiffCounts(additions, deletions)
                }
            }
            if (expanded) {
                Popup(
                    popupPositionProvider = DropdownPositionProvider(flipOnOverflow = true),
                    onDismissRequest = { expanded = false },
                    properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
                ) {
                    Column(
                        Modifier
                            .width(IntrinsicSize.Max)
                            .widthIn(min = 150.dp)
                            .background(DevEcoTheme.popupBackground, RoundedCornerShape(6.dp))
                            .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(6.dp))
                            .padding(vertical = 4.dp),
                    ) {
                        ChangesFilter.entries.forEach { option ->
                            ChangesRangeItem(
                                option = option,
                                selected = option == tabState.changesFilter,
                            ) {
                                expanded = false
                                onTabState { it.copy(changesFilter = option) }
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
        }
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
            .hoverable { hovered = it }
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            option.title,
            color = if (selected) DevEcoTheme.previewedFileFg else DevEcoTheme.foreground,
            fontSize = 12.sp,
            maxLines = 1,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (selected) {
            Spacer(Modifier.width(12.dp))
            Icon(
                key = RangeCheckIconKey,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = DevEcoTheme.previewedFileFg,
            )
        }
    }
}

/** Same check the message actions use, so a menu selection reads identically. */
private val RangeCheckIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)

/** The tab body: the list, the diff, and the states that replace them. */
@Composable
private fun ChangesContent(
    project: Project,
    store: PanelDataStore,
    tabId: String,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    val changes = store.changes
    if (store.changesFailed && changes.isEmpty()) {
        ChangesUnavailable { store.refreshChanges() }
        return
    }
    if (changes.isEmpty()) {
        if (!store.changesLoaded && !store.changesLoading) {
            // No read has landed yet and none is running: treat it as a failed
            // read rather than claiming "no changes" (§9.4).
            ChangesUnavailable { store.refreshChanges() }
            return
        }
        // A range switch clears the list before the new read lands; say "loading"
        // instead of claiming the new range has no changes.
        if (store.changesLoading && !store.changesLoaded) {
            ChangesLoading()
            return
        }
        PanelEmptyState(PanelTabType.CHANGES, "panel.changes.empty", "panel.changes.empty.hint")
        return
    }
    val density = LocalDensity.current
    // The filter is the jump-to-file entry (v8): typing narrows the list and
    // the diff follows the first surviving hit, so the file never opens in the IDE.
    val visibleChanges = remember(changes, tabState.listFilter) { filterChanges(changes, tabState.listFilter) }
    val selected = visibleChanges.firstOrNull { it.path == tabState.selectedPath } ?: visibleChanges.firstOrNull()
    LaunchedEffect(selected?.path, tabState.selectedPath) {
        val path = selected?.path ?: return@LaunchedEffect
        if (tabState.selectedPath != path) onTabState { it.copy(selectedPath = path) }
    }
    if (selected == null) {
        ChangesFilteredEmpty()
        return
    }
    val minListPx = with(density) { PanelMetrics.CHANGES_LIST_MIN_WIDTH_DP.dp.toPx() }
    val diffMinPx = with(density) { PanelMetrics.DIFF_MIN_WIDTH_DP.dp.toPx() }
    val dividerPx = with(density) { 5.dp.toPx() }
    Column(Modifier.fillMaxSize()) {
        StaleNote(store.changesFailed)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val totalPx = constraints.maxWidth.toFloat()
            // Too narrow for both panes: the list takes the whole tab and the
            // diff is a detail level with its own Back action (spec: degrade to
            // a single column).
            val singlePane = totalPx < minListPx + diffMinPx + dividerPx
            if (singlePane) {
                ChangesSinglePane(project, visibleChanges, selected, tabState, onTabState)
            } else {
                ChangesSplitPane(project, visibleChanges, selected, tabState, onTabState, totalPx, minListPx, diffMinPx)
            }
        }
    }
}

@Composable
private fun ChangesSinglePane(
    project: Project,
    visibleChanges: List<ChangeEntry>,
    selected: ChangeEntry,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    // List and diff share one column; `diffVisible` is a transient local so a
    // collapsed panel does not persist a half-open detail level. Picking a file
    // from the list opens the diff; Back returns to the list.
    var diffVisible by remember { mutableStateOf(false) }
    if (!diffVisible) {
        ChangesListPane(
            visibleChanges,
            selected.path,
            tabState,
            onTabState,
            Modifier.fillMaxSize(),
            onOpen = { diffVisible = true },
        )
        return
    }
    Box(Modifier.fillMaxSize()) {
        DiffPane(project, selected, Modifier.fillMaxSize())
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(6.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(DevEcoTheme.messageBackground.copy(alpha = 0.82f)),
        ) {
            PanelAction(
                icon = AllIconsKeys.General.ArrowLeft,
                tooltip = MyMessageBundle.message("panel.back"),
                onClick = { diffVisible = false },
            )
        }
    }
}

@Composable
private fun ChangesSplitPane(
    project: Project,
    visibleChanges: List<ChangeEntry>,
    selected: ChangeEntry,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    totalPx: Float,
    minListPx: Float,
    diffMinPx: Float,
) {
    val density = LocalDensity.current
    val dividerPx = with(density) { 5.dp.toPx() }
    val available = totalPx - dividerPx
    val listPx = (available * tabState.listFraction).coerceIn(minListPx, (available - diffMinPx).coerceAtLeast(minListPx))
    val loFraction = minListPx / available
    val hiFraction = ((available - diffMinPx) / available).coerceAtLeast(loFraction)
    Row(Modifier.fillMaxSize()) {
        ChangesListPane(
            visibleChanges,
            selected.path,
            tabState,
            onTabState,
            Modifier.width(with(density) { listPx.toDp() }).fillMaxHeight(),
        )
        // Draggable divider (v8): the fraction is clamped so neither pane can
        // be squeezed under its minimum width.
        Box(
            Modifier
                .width(5.dp)
                .fillMaxHeight()
                .draggable(
                    state = rememberDraggableState { delta ->
                        val next = (listPx + delta) / available
                        onTabState { it.copy(listFraction = next.coerceIn(loFraction, hiFraction)) }
                    },
                    orientation = Orientation.Horizontal,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.width(1.dp).fillMaxHeight().background(DevEcoTheme.lightOverlay.copy(alpha = 0.6f)))
        }
        DiffPane(project, selected, Modifier.weight(1f).fillMaxHeight())
    }
}

/** Name / relative-path fragment match, case-insensitive; "" matches everything. */
internal fun filterChanges(changes: List<ChangeEntry>, fragment: String): List<ChangeEntry> {
    val needle = fragment.trim().lowercase()
    if (needle.isEmpty()) return changes
    return changes.filter { entry ->
        entry.name.lowercase().contains(needle) || entry.path.replace('\\', '/').lowercase().contains(needle)
    }
}

internal data class ChangeGroup(val directory: String, val entries: List<ChangeEntry>)

/** Root-level files land in "."; everything else is grouped by its relative directory. */
internal fun groupChangesByDirectory(changes: List<ChangeEntry>): List<ChangeGroup> =
    changes
        .groupBy { it.directory.ifEmpty { "." } }
        .map { (directory, entries) -> ChangeGroup(directory, entries.sortedBy { it.name }) }
        .sortedWith(compareBy({ it.directory != "." }, { it.directory.lowercase() }))

/** Filter field plus directory-grouped file rows used by the changes page. */
@Composable
private fun ChangesListPane(
    changes: List<ChangeEntry>,
    selectedPath: String?,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
) {
    val groups = remember(changes) { groupChangesByDirectory(changes) }
    // Directories are expanded unless the user collapsed them (v8).
    var collapsed by remember { mutableStateOf(setOf<String>()) }
    Column(modifier) {
        ChangesFilterField(tabState.listFilter) { value -> onTabState { it.copy(listFilter = value) } }
        LazyColumn(
            Modifier.fillMaxSize().background(panelBackground).padding(horizontal = 5.dp, vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            groups.forEach { group ->
                item(key = "dir:${group.directory}") {
                    val open = group.directory !in collapsed
                    DirectoryHeader(group.directory, group.entries.size, open) {
                        collapsed = if (open) collapsed + group.directory else collapsed - group.directory
                    }
                }
                if (group.directory !in collapsed) {
                    items(group.entries, key = { it.path }) { entry ->
                        ChangeRow(entry, entry.path == selectedPath) {
                            onTabState { it.copy(selectedPath = entry.path) }
                            onOpen?.invoke()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChangesFilteredEmpty() {
    PanelEmptyState(PanelTabType.CHANGES, "panel.changes.filter.empty", "panel.changes.filter.empty.hint")
}

/** A range switch cleared the list and the new read has not landed yet. */
@Composable
private fun ChangesLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(MyMessageBundle.message("panel.changes.loading"), color = DevEcoTheme.muted, fontSize = 12.sp)
    }
}

@Composable
private fun DirectoryHeader(directory: String, count: Int, expanded: Boolean, onToggle: () -> Unit) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (hovered) DevEcoTheme.hover else Color.Transparent)
            .hoverable { hovered = it }
            .clickable(onClick = onToggle)
            .padding(start = 6.dp, end = 10.dp, top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = if (expanded) AllIconsKeys.General.ArrowDown else AllIconsKeys.General.ArrowRight,
            contentDescription = null,
            modifier = Modifier.size(12.dp),
            tint = DevEcoTheme.muted,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            directory,
            color = DevEcoTheme.muted,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text("$count", color = DevEcoTheme.muted.copy(alpha = 0.7f), fontSize = 10.sp)
    }
}

/** Same visual language as the project-files filter box (§8.3). */
@Composable
private fun ChangesFilterField(value: String, onValue: (String) -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(DevEcoTheme.subtleOverlay)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(AllIconsKeys.Actions.Search, null, Modifier.size(14.dp), tint = DevEcoTheme.muted)
            Spacer(Modifier.width(6.dp))
            Box(Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(
                        MyMessageBundle.message("panel.changes.filter.hint"),
                        color = DevEcoTheme.muted,
                        fontSize = 11.sp,
                    )
                }
                androidx.compose.foundation.text.BasicTextField(
                    value = value,
                    onValueChange = { onValue(it.take(200)) },
                    singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(color = DevEcoTheme.foreground, fontSize = 11.sp),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(DevEcoTheme.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** The read failed: never presented as "no changes" (§9.4). */
@Composable
private fun ChangesUnavailable(onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        TabTypeIcon(PanelTabType.CHANGES, Modifier.size(28.dp), DevEcoTheme.muted.copy(alpha = 0.6f))
        Spacer(Modifier.height(12.dp))
        Text(MyMessageBundle.message("panel.changes.failed"), color = DevEcoTheme.foreground, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        Text(MyMessageBundle.message("panel.changes.failed.hint"), color = DevEcoTheme.muted, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        PanelTextButton(MyMessageBundle.message("panel.changes.retry"), onClick = onRetry)
    }
}

/** A failed refresh keeps the previous list on screen but marks it stale. */
@Composable
private fun StaleNote(stale: Boolean) {
    if (!stale) return
    Row(
        Modifier.fillMaxWidth().background(DevEcoTheme.subtleOverlay).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = AllIconsKeys.General.Warning,
            contentDescription = null,
            modifier = Modifier.size(12.dp),
            tint = DevEcoTheme.warning,
        )
        Spacer(Modifier.width(6.dp))
        Text(MyMessageBundle.message("panel.changes.stale"), color = DevEcoTheme.muted, fontSize = 11.sp)
    }
}

@Composable
private fun ChangeRow(entry: ChangeEntry, selected: Boolean, onClick: () -> Unit) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    selected -> DevEcoTheme.selectedHoveredSessionBg
                    hovered -> DevEcoTheme.hover
                    else -> Color.Transparent
                },
            )
            .hoverable { hovered = it }
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.Top,
    ) {
        FileIcon(filePath = entry.path, modifier = Modifier.padding(top = 1.dp).size(16.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                color = if (selected) DevEcoTheme.previewedFileFg else DevEcoTheme.foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (entry.status == ChangeStatus.DELETED) TextDecoration.LineThrough else null,
            )
            Spacer(Modifier.height(2.dp))
            Row {
                DiffCounts(
                    entry.additions,
                    entry.deletions,
                    additionsColor = DevEcoTheme.green,
                    deletionsColor = DevEcoTheme.red,
                )
            }
        }
    }
}

/**
 * Hosts the platform diff content. The request is prepared off the EDT and the
 * [SimpleDiffViewer] is built on it, without the normal request-panel toolbar,
 * file header or content titles. This composable sits inside `BoxWithConstraints`,
 * whose subcomposition can be discarded during measure, so every platform object
 * is created from the applied effect rather than the composition body (§15.3).
 */
@Composable
private fun DiffPane(project: Project, entry: ChangeEntry, modifier: Modifier = Modifier) {
    // Only a plain container is built here; every platform object arrives through
    // the effect below, which Compose applies after the composition commits.
    val host = remember { JPanel(BorderLayout()).apply { isOpaque = true } }
    val swingContainer = remember {
        JPanel(BorderLayout()).apply {
            isOpaque = true
            add(host, BorderLayout.CENTER)
        }
    }
    var failed by remember(entry.path) { mutableStateOf(false) }
    DisposableEffect(entry.path, entry.beforeText, entry.afterText) {
        val request = DiffRequest(project, entry)
        ApplicationManager.getApplication().executeOnPooledThread {
            request.prepare()
            ApplicationManager.getApplication().invokeLater {
                if (request.cancelled) return@invokeLater
                failed = !request.mount(host)
            }
        }
        onDispose { request.dispose() }
    }
    // The container stays mounted either way: a failure only overlays a hint, so
    // a later successful mount for the same file still lands in a live host.
    Box(modifier) {
        SwingPanel(
            modifier = Modifier.fillMaxSize(),
            background = DevEcoTheme.messageBackground,
            factory = { swingContainer },
        )
        if (failed) {
            Box(
                Modifier.fillMaxSize().background(DevEcoTheme.messageBackground),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    MyMessageBundle.message("panel.changes.diff.failed"),
                    color = DevEcoTheme.muted,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

/**
 * One mounted diff. [prepare] runs on a pooled thread, [mount] and [dispose] on
 * the EDT; [cancelled] lets a mount that lands after the tab switched files drop
 * itself instead of rendering a stale file.
 */
internal class DiffRequest(private val project: Project, private val entry: ChangeEntry) {
    private var request: SimpleDiffRequest? = null
    private var viewer: SimpleDiffViewer? = null
    private var mountedHost: JPanel? = null
    var cancelled = false
        private set

    fun prepare() {
        if (cancelled) return
        runCatching {
            val factory = DiffContentFactory.getInstance()
            val fileType = FileTypeManager.getInstance().getFileTypeByFileName(entry.name)
            request = SimpleDiffRequest(
                entry.path,
                factory.create(project, entry.beforeText.orEmpty(), fileType),
                factory.create(project, entry.afterText.orEmpty(), fileType),
                MyMessageBundle.message("panel.changes.before"),
                MyMessageBundle.message("panel.changes.after"),
            )
        }.onFailure { log.warn("panel: diff viewer preparation failed for '${entry.path}'", it) }
    }

    /** False when the viewer could not be built; the caller shows a hint instead. */
    fun mount(host: JPanel): Boolean {
        val prepared = request
        if (cancelled || prepared == null) return false
        return runCatching {
            val diffViewer = ChromeLessDiffViewer(PanelDiffContext(project), prepared)
            viewer = diffViewer
            diffViewer.init()
            host.removeAll()
            host.add(diffViewer.component, BorderLayout.CENTER)
            mountedHost = host
            host.revalidate()
            host.repaint()
        }.onFailure {
            // A viewer that failed during init may not have registered all of
            // its listeners; the platform asserts if dispose then removes them.
            runCatching { viewer?.dispose() }
            viewer = null
            log.warn("panel: diff viewer mount failed for '${entry.path}'", it)
        }.isSuccess
    }

    fun dispose() {
        cancelled = true
        // Detach before disposing so the viewer's editors are released while
        // their component is out of the hierarchy.
        mountedHost?.let { host ->
            host.removeAll()
            host.revalidate()
            host.repaint()
        }
        mountedHost = null
        viewer?.dispose()
        viewer = null
        request = null
    }

    private companion object {
        val log = Logger.getInstance(DiffRequest::class.java)
    }
}

/**
 * The platform viewer without the header band normally supplied by
 * `DiffRequestPanel`. Empty titles remove the "修改前 / 修改后" strip while the
 * editors, line numbers, folding and synchronized scrolling stay native.
 */
private class ChromeLessDiffViewer(
    context: DiffContext,
    request: SimpleDiffRequest,
) : SimpleDiffViewer(context, request) {
    override fun createTitles(): List<JComponent> = List(2) {
        JPanel().apply {
            isVisible = false
            preferredSize = Dimension(0, 0)
            minimumSize = Dimension(0, 0)
        }
    }
}

private class PanelDiffContext(private val target: Project) : DiffContext() {
    override fun getProject(): Project = target

    override fun isWindowFocused(): Boolean = true

    override fun isFocusedInWindow(): Boolean = true

    override fun requestFocusInWindow() {}
}
