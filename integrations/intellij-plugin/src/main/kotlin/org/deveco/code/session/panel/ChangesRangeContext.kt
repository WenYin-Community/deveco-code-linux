package org.deveco.code.session.panel

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.util.clickable
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private const val BRANCH_POPUP_WIDTH = 320
private const val BRANCH_SEARCH_HEIGHT = 44
private const val BRANCH_ROW_HEIGHT = 36
private const val BRANCH_MESSAGE_HEIGHT = 36
private const val MAX_VISIBLE_BRANCHES = 6
private const val BRANCH_LIST_MAX_HEIGHT = MAX_VISIBLE_BRANCHES * BRANCH_ROW_HEIGHT
private const val BRANCH_CHIP_MAX_WIDTH_WEIGHT = 1f

private fun branchListHeight(
    list: DevEcoHttpApi.VcsBranchList,
    loading: Boolean,
    failed: Boolean,
    query: String,
): Int {
    val filteredCount = filterBranches(list.branches, query).size
    val showEmpty =
        filteredCount == 0 &&
            (query.isNotBlank() || (list.branches.isEmpty() && !loading && !failed))
    var height = filteredCount * BRANCH_ROW_HEIGHT
    if (showEmpty) height += BRANCH_MESSAGE_HEIGHT
    if (list.truncated) height += BRANCH_MESSAGE_HEIGHT
    if (loading && list.branches.isEmpty()) height += BRANCH_MESSAGE_HEIGHT
    return height.coerceAtMost(BRANCH_LIST_MAX_HEIGHT)
}

private fun branchPopupHeight(
    list: DevEcoHttpApi.VcsBranchList?,
    loading: Boolean,
    failed: Boolean,
    query: String,
): Int {
    if (list == null) return BRANCH_SEARCH_HEIGHT + BRANCH_MESSAGE_HEIGHT
    val failedHeight = if (failed) BRANCH_MESSAGE_HEIGHT else 0
    return BRANCH_SEARCH_HEIGHT + failedHeight + branchListHeight(list, loading, failed, query)
}

/**
 * The compact context row under the range bar. Committed reads name the exact
 * commit they show; branch reads show the checked-out branch and let the user
 * choose only the comparison branch on the right of the arrow.
 */
@Composable
internal fun VcsRangeContext(
    store: PanelDataStore,
    tabId: String,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    if (!tabState.changesFilter.isVcs) return
    val info = store.vcsInfo ?: return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            !info.isGit -> ContextText(
                MyMessageBundle.message(
                    if (tabState.changesFilter.sessionFallback) {
                        "panel.changes.vcs.nonGitSession"
                    } else {
                        "panel.changes.vcs.nonGit"
                    },
                ),
                Modifier.weight(1f),
            )
            tabState.changesFilter == ChangesFilter.BRANCH -> {
                BranchRangeChips(store, tabId, tabState, onTabState, info, Modifier.weight(1f))
            }
            tabState.changesFilter == ChangesFilter.COMMITTED -> {
                ContextText(
                    commitScopeSummary(store.activeSelection, store.changesResolution, info),
                    Modifier.weight(1f),
                )
            }
            else -> {
                val branch = info.branch ?: MyMessageBundle.message("panel.changes.vcs.detached")
                ContextText(
                    MyMessageBundle.message(
                        "panel.changes.vcs.rangeContext",
                        branch,
                        MyMessageBundle.message(tabState.changesFilter.comparisonKey),
                    ),
                    Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ContextText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = DevEcoTheme.muted,
        fontSize = 10.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun BranchRangeChips(
    store: PanelDataStore,
    tabId: String,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    info: DevEcoHttpApi.VcsInfo,
    modifier: Modifier = Modifier,
) {
    val selection = store.activeSelection
    LaunchedEffect(tabState.changesFilter, info.isGit) {
        if (tabState.changesFilter == ChangesFilter.BRANCH && info.isGit) {
            store.vcsPicker.loadBranches()
        }
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        BranchLabelChip(
            label = branchSourceLabel(selection.branchSource, info),
            tooltip = branchSourceLabel(selection.branchSource, info),
            modifier = Modifier.weight(BRANCH_CHIP_MAX_WIDTH_WEIGHT, fill = false),
        )
        Text("→", color = DevEcoTheme.muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 5.dp))
        val targetRef = selection.branchTargetRef
        val targetLabel =
            if (targetRef == null) {
                MyMessageBundle.message("panel.changes.branch.choose")
            } else {
                shortRefName(targetRef)
            }
        BranchPickerChip(
            label = targetLabel,
            active = targetRef != null,
            tooltip = targetLabel,
            store = store,
            modifier = Modifier.weight(BRANCH_CHIP_MAX_WIDTH_WEIGHT, fill = false),
        ) { ref ->
            store.selectBranchTarget(tabId, ref)
            onTabState { it.copy(branchBaseRef = ref) }
        }
    }
}

@Composable
private fun BranchLabelChip(
    label: String,
    tooltip: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(6.dp)
    PanelSwingTooltip(text = tooltip, modifier = modifier) {
        Row(
            Modifier
                .clip(shape)
                .background(DevEcoTheme.subtleOverlay)
                .border(1.dp, DevEcoTheme.popupBorder, shape)
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                color = DevEcoTheme.foreground,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

@Composable
private fun BranchPickerChip(
    label: String,
    active: Boolean,
    tooltip: String,
    store: PanelDataStore,
    modifier: Modifier = Modifier,
    onPick: (String) -> Unit,
) {
    val host = LocalPanelSwingHost.current
    val density = LocalDensity.current
    var anchor by remember { mutableStateOf<Rect?>(null) }
    var popup by remember { mutableStateOf<JBPopup?>(null) }
    var hovered by remember { mutableStateOf(false) }

    fun closePopup() {
        val current = popup
        popup = null
        current?.cancel()
    }

    fun openPopup() {
        val hostComponent = host ?: return
        val anchorRect = anchor ?: return
        val screen = screenBoundsInHost(hostComponent) ?: return
        fun boundsFor(height: Int): PickerPopupBounds =
            pickerPopupBounds(
                anchor = logicalAnchor(anchorRect, density.density),
                container = screen,
                menuWidth = BRANCH_POPUP_WIDTH,
                menuHeight = height,
                alignEnd = false,
            )
        store.vcsPicker.loadBranches()
        val initialHeight =
            branchPopupHeight(
                list = store.vcsPicker.branches,
                loading = store.vcsPicker.branchesLoading,
                failed = store.vcsPicker.branchesFailed,
                query = "",
            )
        val bounds = boundsFor(initialHeight)
        closePopup()
        lateinit var created: JBPopup
        created =
            showPanelPopup(hostComponent, bounds.toRectangle()) { dismiss ->
                BranchPickerContent(
                    store = store,
                    onPick = { ref ->
                        onPick(ref)
                        if (popup === created) popup = null
                        dismiss()
                    },
                    onDismiss = {
                        if (popup === created) popup = null
                        dismiss()
                    },
                    onHeightChange = { height ->
                        val current = popup
                        if (current != null && current === created) {
                            updatePanelPopupBounds(created, hostComponent, boundsFor(height).toRectangle())
                        }
                    },
                )
            }
        created.addListener(
            object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) {
                    if (popup === created) popup = null
                }
            },
        )
        popup = created
    }

    DisposableEffect(Unit) {
        onDispose { popup?.cancel() }
    }

    val shape = RoundedCornerShape(6.dp)
    PanelSwingTooltip(text = tooltip, modifier = modifier) {
        Row(
            Modifier
                .onGloballyPositioned { anchor = it.boundsInWindow() }
                .clip(shape)
                .background(
                    when {
                        hovered -> DevEcoTheme.hover
                        active -> DevEcoTheme.subtleOverlay
                        else -> Color.Transparent
                    },
                )
                .border(1.dp, DevEcoTheme.popupBorder, shape)
                .hoverable { hovered = it }
                .clickable { openPopup() }
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                color = if (active) DevEcoTheme.foreground else DevEcoTheme.muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(2.dp))
            Icon(
                key = AllIconsKeys.General.ArrowDown,
                contentDescription = MyMessageBundle.message("panel.changes.branch.choose"),
                modifier = Modifier.size(10.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BranchPickerContent(
    store: PanelDataStore,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
    onHeightChange: (Int) -> Unit,
) {
    val list = store.vcsPicker.branches
    val selection = store.activeSelection
    val loading = store.vcsPicker.branchesLoading
    val failed = store.vcsPicker.branchesFailed
    var query by remember { mutableStateOf("") }
    val filtered = remember(list, query) { filterBranches(list?.branches.orEmpty(), query) }
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    var highlighted by remember { mutableStateOf(0) }
    var hoveredIndex by remember { mutableStateOf<Int?>(null) }
    val itemCount = filtered.size
    val popupHeight = branchPopupHeight(list, loading, failed, query)
    var reportedHeight by remember { mutableStateOf(-1) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { focusRequester.requestFocus() }
    }
    LaunchedEffect(popupHeight) {
        if (popupHeight != reportedHeight) {
            reportedHeight = popupHeight
            onHeightChange(popupHeight)
        }
    }
    LaunchedEffect(query) {
        highlighted = 0
        hoveredIndex = null
    }
    LaunchedEffect(itemCount) {
        highlighted = highlighted.coerceIn(0, maxOf(0, itemCount - 1))
        hoveredIndex = hoveredIndex?.coerceIn(0, maxOf(0, itemCount - 1))
    }
    LaunchedEffect(highlighted, itemCount) {
        if (itemCount > 0) listState.animateScrollToItem(highlighted.coerceIn(0, itemCount - 1))
    }

    fun pickHighlighted() {
        val selectedIndex = hoveredIndex ?: highlighted
        filtered.getOrNull(selectedIndex.coerceIn(0, maxOf(0, itemCount - 1)))?.let { onPick(it.ref) }
    }

    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier
            .fillMaxSize()
            .clip(shape)
            .background(DevEcoTheme.popupBackground)
            .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.65f), shape),
    ) {
        BranchSearchField(query, focusRequester, onQuery = { query = it.take(120) }) { key ->
            when (key) {
                Key.DirectionDown -> {
                    hoveredIndex = null
                    if (itemCount > 0) highlighted = (highlighted + 1).coerceAtMost(itemCount - 1)
                    true
                }
                Key.DirectionUp -> {
                    hoveredIndex = null
                    highlighted = (highlighted - 1).coerceAtLeast(0)
                    true
                }
                Key.Enter, Key.NumPadEnter -> {
                    pickHighlighted()
                    true
                }
                Key.Escape -> {
                    onDismiss()
                    true
                }
                else -> false
            }
        }
        if (failed) {
            BranchMessage(MyMessageBundle.message("panel.changes.branch.failed")) {
                store.vcsPicker.loadBranches(force = true)
            }
            if (list == null) return@Column
        }
        if (list == null) {
            BranchMessage(MyMessageBundle.message("panel.changes.loading"))
            return@Column
        }
        val listHeight = branchListHeight(list, loading, failed, query)
        Box(Modifier.fillMaxWidth().height(listHeight.dp)) {
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                itemsIndexed(filtered, key = { _, branch -> branch.ref }) { index, branch ->
                    BranchRow(
                        name = branch.name,
                        selected = selection.branchTargetRef == branch.ref,
                        highlighted = (hoveredIndex ?: highlighted) == index,
                        oid = branch.oid.take(7),
                        onHover = { hovered ->
                            if (hovered) {
                                hoveredIndex = index
                            } else if (hoveredIndex == index) {
                                hoveredIndex = null
                            }
                        },
                    ) {
                        onPick(branch.ref)
                    }
                }
                val showEmpty =
                    filtered.isEmpty() &&
                        (query.isNotBlank() || (list.branches.isEmpty() && !loading && !failed))
                if (showEmpty) {
                    item(key = "empty") { BranchMessage(MyMessageBundle.message("panel.changes.branch.empty")) }
                }
                if (list.truncated) {
                    item(key = "truncated") {
                        BranchMessage(MyMessageBundle.message("panel.changes.branch.truncated", list.branches.size))
                    }
                }
                if (loading && list.branches.isEmpty()) {
                    item(key = "loading") { BranchMessage(MyMessageBundle.message("panel.changes.loading")) }
                }
            }
            val layout = listState.layoutInfo
            if (layout.visibleItemsInfo.isNotEmpty() && layout.totalItemsCount > layout.visibleItemsInfo.size) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier.align(Alignment.CenterEnd).height(listHeight.dp).padding(end = 2.dp),
                    style = ScrollbarStyle(
                        minimalHeight = 16.dp,
                        thickness = 6.dp,
                        shape = RoundedCornerShape(3.dp),
                        hoverDurationMillis = 300,
                        unhoverColor = DevEcoTheme.scrollbarThumb.copy(alpha = 0.55f),
                        hoverColor = DevEcoTheme.scrollbarThumbHover.copy(alpha = 0.8f),
                    ),
                )
            }
        }
    }
}

@Composable
private fun BranchSearchField(
    value: String,
    focusRequester: FocusRequester,
    onQuery: (String) -> Unit,
    onKey: (Key) -> Boolean,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(BRANCH_SEARCH_HEIGHT.dp)
            .background(DevEcoTheme.popupBackground),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(AllIconsKeys.Actions.Search, null, Modifier.size(16.dp), tint = DevEcoTheme.muted)
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(
                        MyMessageBundle.message("panel.changes.branch.search"),
                        color = DevEcoTheme.muted,
                        fontSize = 13.sp,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 13.sp),
                    cursorBrush = SolidColor(DevEcoTheme.accent),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                onKey(event.key)
                            },
                )
            }
        }
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(1.dp)
                .background(DevEcoTheme.popupBorder.copy(alpha = 0.45f)),
        )
    }
}

@Composable
private fun BranchRow(
    name: String,
    selected: Boolean,
    highlighted: Boolean,
    oid: String? = null,
    onHover: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .height(BRANCH_ROW_HEIGHT.dp)
            .background(
                when {
                    selected -> DevEcoTheme.previewedFileBg
                    highlighted -> DevEcoTheme.subtleOverlay.copy(alpha = 0.85f)
                    hovered -> DevEcoTheme.subtleOverlay.copy(alpha = 0.5f)
                    else -> Color.Transparent
                },
            )
            .hoverable {
                hovered = it
                onHover(it)
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            name,
            color = if (selected) DevEcoTheme.previewedFileFg else DevEcoTheme.foreground,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!oid.isNullOrBlank()) {
            Spacer(Modifier.width(6.dp))
            Text(oid, color = DevEcoTheme.muted, fontSize = 10.sp, maxLines = 1)
        }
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
}

@Composable
private fun BranchMessage(text: String, onRetry: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().height(BRANCH_MESSAGE_HEIGHT.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = DevEcoTheme.muted,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onRetry != null) {
            PanelTextButton(MyMessageBundle.message("panel.changes.retry"), onClick = onRetry)
        }
    }
}
