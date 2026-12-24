package org.deveco.code.session.ui.composer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import kotlinx.coroutines.launch
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.configuration.ModelChoice
import org.deveco.code.session.ui.messages.DropdownIconKey
import org.deveco.code.util.handCursor
import org.deveco.code.util.openProductSettings
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import kotlin.math.roundToInt

private val MODEL_LIST_MAX_HEIGHT = 300.dp
private val MODEL_ROW_HEIGHT = 48.dp
private val ADD_MODEL_ROW_HEIGHT = 36.dp
private val MODEL_LIST_WIDTH = 332.dp
private val MODEL_DETAILS_WIDTH = 248.dp
private val MODEL_DETAILS_GAP = 6.dp
private const val POPUP_ANCHOR_GAP = 2 // px gap between the anchor and the popup
internal val ModelIconKey = PathIconKey(
    if (JBColor.isBright()) "/icons/model-light.svg" else "/icons/model-dark.svg",
    DevEcoTheme::class.java,
)
private val AddIconKey = PathIconKey(
    if (JBColor.isBright()) "/icons/add-light.svg" else "/icons/add-dark.svg",
    DevEcoTheme::class.java,
)
private val SearchIconKey = PathIconKey(
    if (JBColor.isBright()) "/icons/search-light.svg" else "/icons/search-dark.svg",
    DevEcoTheme::class.java,
)

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun ModelSelector(
    controller: SessionController,
    muted: Color,
    project: Project,
    inputFocusRequester: FocusRequester,
    showText: Boolean = true,
    showProvider: Boolean = true,
    showEffort: Boolean = true,
    showChevron: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    var showModels by remember { mutableStateOf(false) }
    var collapsedWidthPx by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    val collapsedWidth = with(density) { collapsedWidthPx.toDp() }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val enabled = controller.models.isNotEmpty()
    val editingEffort = expanded && !showModels

    // Focus is restored to the prompt input only after the popup has fully
    // left composition. Requesting it synchronously while the popup window is
    // still being disposed loses the request (or strands the AWT input method
    // on the dying popup window), after which the prompt input's IME — the
    // Chinese/English toggle — stops engaging until the field regains focus.
    var pendingRefocus by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (!expanded && pendingRefocus) {
            pendingRefocus = false
            withFrameNanos { }
            withFrameNanos { }
            inputFocusRequester.requestFocus()
        }
    }

    // The "add model" row defers opening the settings dialog until the popup
    // window has fully left composition (same two-frame settling as the refocus
    // path above): the dialog builds the whole configurable tree on the EDT
    // and then enters a modal event pump, which must not interleave with the
    // popup's disposal and focus handoff. The pendingOpenSettings guard makes
    // the deferral single-flight: a second trigger before recomposition (double
    // click, double Enter) sees expanded == false and does nothing. If this
    // composable is unmounted during the wait (session switch, tool window
    // teardown), the click is dropped by design — a modal dialog popping over
    // an in-progress teardown would be worse than a lost click.
    var pendingOpenSettings by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (!expanded && pendingOpenSettings) {
            pendingOpenSettings = false
            withFrameNanos { }
            withFrameNanos { }
            project.openProductSettings("ai.coding.models")
        }
    }

    val selectedModel = controller.selectedModel
    val modelDescription = selectedModel
        ?.let { modelLabelParts(it).first }
        ?: MyMessageBundle.message("composer.model.auto")
    val windowSize = LocalWindowInfo.current.containerSize
    var selectorBounds by remember { mutableStateOf(IntRect(0, 0, 0, 0)) }

    Box(
        Modifier.onGloballyPositioned { coordinates ->
            val bounds = coordinates.boundsInWindow()
            selectorBounds = IntRect(
                bounds.left.roundToInt(),
                bounds.top.roundToInt(),
                bounds.right.roundToInt(),
                bounds.bottom.roundToInt(),
            )
        },
    ) {
        Tooltip(
            tooltip = { Text(MyMessageBundle.message("session.model.selector"), fontSize = 12.sp) },
        ) {
            Row(
                Modifier.clip(RoundedCornerShape(7.dp))
                    .background(
                        when {
                            expanded -> DevEcoTheme.subtleOverlay.copy(alpha = 0.9f)
                            hovered -> DevEcoTheme.subtleOverlay.copy(alpha = 0.65f)
                            else -> Color.Transparent
                        }
                    )
                    .clickable(
                        enabled = enabled,
                        interactionSource = interactionSource,
                        indication = null,
                    ) {
                        showModels = controller.efforts.isEmpty()
                        expanded = true
                    }
                    .handCursor(enabled = enabled)
                    .onSizeChanged { if (!editingEffort) collapsedWidthPx = it.width }
                    .then(
                        if (editingEffort) Modifier.widthIn(min = collapsedWidth) else Modifier
                    )
                    .widthIn(min = if (showText || showChevron) 0.dp else 32.dp)
                    .padding(
                        horizontal = when {
                            showText -> 10.dp
                            showChevron -> 8.dp
                            else -> 4.dp
                        },
                        vertical = 5.dp,
                    ),
                horizontalArrangement = when {
                    editingEffort || (!showText && !showChevron) -> Arrangement.Center
                    else -> Arrangement.Start
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (editingEffort) {
                    val effortLabelVisible = remember { MutableTransitionState(false) }
                    effortLabelVisible.targetState = true
                    AnimatedVisibility(
                        visibleState = effortLabelVisible,
                        enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 3 },
                    ) {
                        Text(
                            MyMessageBundle.message("session.effort.selector"),
                            color = if (enabled) Color.Unspecified else muted,
                            maxLines = 1,
                        )
                    }
                } else {
                    Icon(
                        key = ModelIconKey,
                        contentDescription = if (showText) null else modelDescription,
                        modifier = Modifier.size(14.dp),
                        tint = if (enabled) DevEcoTheme.controlIcon else muted,
                    )
                    if (showText) {
                        Spacer(Modifier.width(5.dp))
                        if (selectedModel == null) {
                            Text(
                                MyMessageBundle.message("composer.model.auto"),
                                color = if (enabled) Color.Unspecified else muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            val (modelName, providerName) = modelLabelParts(selectedModel)
                            Text(
                                modelName,
                                color = if (enabled) Color.Unspecified else muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 130.dp),
                            )
                            if (showProvider && providerName.isNotBlank() && providerName != modelName) {
                                Text(
                                    "·",
                                    color = muted.copy(alpha = 0.55f),
                                    modifier = Modifier.padding(horizontal = 5.dp),
                                )
                                Text(
                                    providerName,
                                    color = muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 100.dp),
                                )
                            }
                        }
                        if (showEffort) {
                            controller.selectedEffort?.let { effort ->
                                Spacer(Modifier.width(7.dp))
                                Text(
                                    effort.name,
                                    color = if (enabled) Color.Unspecified else muted,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    if (showChevron) {
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            key = DropdownIconKey,
                            contentDescription = MyMessageBundle.message("session.model.selector"),
                            modifier = Modifier.size(12.dp).rotate(if (expanded) 180f else 0f),
                        )
                    }
                }
            }
        }

        if (expanded && enabled) {
            // The trigger is one button for "model · effort", matching the
            // native composer. Opening it starts on the effort slider when the
            // model exposes effort tiers; clicking the model name inside that
            // panel swaps to the model list instead of closing/reopening.
            // String overload of BasicTextField (the TextFieldValue one breaks CJK
            // composition on the second keystroke, CMP-9380); onValueChange still
            // reports the in-flight composition text, so the filter tracks what the
            // user actually sees.
            var queryValue by remember { mutableStateOf("") }
            val scrollState = rememberScrollState()
            fun filterFor(query: String) =
                if (query.isBlank()) controller.models
                else {
                    val q = query.trim().lowercase()
                    controller.models.filter { it.name.lowercase().contains(q) || it.id.lowercase().contains(q) }
                }
            val filteredModels = remember(queryValue, controller.models) { filterFor(queryValue) }
            // Track the measured list height so the scrollbar can be sized to it
            // explicitly. fillMaxHeight() would receive Infinity here because the
            // popup Column has no bounded height, throwing
            // "Size(6 x 2147483647) is out of range" during measure.
            var listHeightPx by remember { mutableStateOf(0) }
            val searchFocusRequester = remember { FocusRequester() }
            val openModelSettings = {
                if (expanded) {
                    expanded = false
                    pendingOpenSettings = true
                }
            }

            // Keyboard navigation over filteredModels plus the pinned "add
            // model" row. The highlight starts on the selected model (first row
            // when it isn't listed), so Enter right after opening keeps the
            // current selection. Recomputed on filter change and clamped on
            // read so an async model-list refresh can't leave it out of range.
            var highlightIndex by remember {
                mutableStateOf(controller.models.indexOfFirst { it.id == controller.selectedModel?.id }.takeIf { it >= 0 } ?: 0)
            }
            val navigableCount = filteredModels.size + 1
            val highlight = highlightIndex.coerceIn(0, navigableCount - 1)
            val scope = rememberCoroutineScope()
            val itemHeightPx = with(density) { MODEL_ROW_HEIGHT.roundToPx() }
            var viewportHeightPx by remember { mutableStateOf(0) }
            // Right-side details flyout follows the model under the pointer, so
            // hovering a row never covers the list the user is browsing.
            var hoveredModel by remember { mutableStateOf<ModelChoice?>(null) }
            val visibleHoveredModel = hoveredModel
                ?.takeIf { candidate -> filteredModels.any { it.id == candidate.id } }
            val listWidthPx = with(density) { MODEL_LIST_WIDTH.roundToPx() }
            val detailsWidthPx = with(density) { MODEL_DETAILS_WIDTH.roundToPx() }
            val detailsGapPx = with(density) { MODEL_DETAILS_GAP.roundToPx() }
            val detailsExtent = if (visibleHoveredModel == null) 0 else detailsWidthPx + detailsGapPx
            val detailsOnLeft = modelDetailsOpenOnLeft(
                selectorBounds.left,
                windowSize.width,
                listWidthPx,
                detailsExtent,
            )
            var listCardHeightPx by remember { mutableStateOf<Int?>(null) }
            val measuredListHeight = listCardHeightPx
            val placePopupAbove = measuredListHeight == null ||
                modelPopupPlacesAbove(selectorBounds.top, measuredListHeight)

            // Keep the highlighted model row inside the visible viewport. The
            // add-model row is pinned below the scroll area, so it needs no
            // scrolling. Rows have a fixed height, so the pixel math is exact.
            fun ensureHighlightVisible(index: Int) {
                // viewportHeightPx == 0 before the list Box is measured (first
                // frame after the popup opens). Scrolling then would mis-target
                // and push the top row out of view, so wait for measurement.
                if (index >= filteredModels.size || viewportHeightPx == 0) return
                val top = index * itemHeightPx
                val bottom = top + itemHeightPx
                val target = when {
                    top < scrollState.value -> top
                    bottom > scrollState.value + viewportHeightPx -> bottom - viewportHeightPx
                    else -> return
                }
                scope.launch { scrollState.scrollTo(target.coerceIn(0, scrollState.maxValue)) }
            }

            fun commitHighlight() {
                if (highlight < filteredModels.size) {
                    val model = filteredModels[highlight]
                    expanded = false
                    if (model.id != controller.selectedModel?.id) controller.selectModel(model.id)
                    pendingRefocus = true
                } else {
                    openModelSettings()
                }
            }

            // Same interception pattern as the prompt input (ComposerContent):
            // plain arrow keys and Enter only. Keys pass through whenever a modifier
            // is held; the prompt input's keys never reach this handler at all.
            // (No composition check: unavailable on the String overload, and on
            // Windows the IME consumes navigation keys while composing.)
            val handleSearchKeyEvent = { event: KeyEvent ->
                if (event.type != KeyEventType.KeyDown ||
                    event.isCtrlPressed || event.isMetaPressed || event.isAltPressed || event.isShiftPressed
                ) {
                    false
                } else {
                    when (event.key) {
                        Key.DirectionUp -> {
                            val next = (highlight - 1 + navigableCount) % navigableCount
                            highlightIndex = next
                            ensureHighlightVisible(next)
                            true
                        }
                        Key.DirectionDown -> {
                            val next = (highlight + 1) % navigableCount
                            highlightIndex = next
                            ensureHighlightVisible(next)
                            true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            commitHighlight()
                            true
                        }
                        Key.Escape -> {
                            expanded = false
                            pendingRefocus = true
                            true
                        }
                        else -> false
                    }
                }
            }

            Popup(
                popupPositionProvider = ModelSelectorPositionProvider(
                    listWidth = listWidthPx,
                    detailsExtent = detailsExtent,
                    detailsOnLeft = detailsOnLeft,
                    listHeight = listCardHeightPx,
                    placeAbove = placePopupAbove,
                ),
                onDismissRequest = {
                    expanded = false
                    // Same refocus path as selecting a model: clicking outside or
                    // pressing Back dismisses the popup, and the prompt input must
                    // regain focus or its IME stops engaging.
                    pendingRefocus = true
                },
                properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
            ) {
                Row {
                    if (visibleHoveredModel != null && detailsOnLeft) {
                        ModelDetailsPane(visibleHoveredModel, muted)
                        Spacer(Modifier.width(MODEL_DETAILS_GAP))
                    }
                    Column(
                        Modifier.width(MODEL_LIST_WIDTH)
                            .shadow(8.dp, RoundedCornerShape(12.dp))
                            .background(DevEcoTheme.popupBackground, RoundedCornerShape(12.dp))
                            .border(
                                1.dp,
                                DevEcoTheme.popupBorder.copy(alpha = 0.55f),
                                RoundedCornerShape(12.dp),
                            )
                            .onSizeChanged { listCardHeightPx = it.height }
                            .padding(6.dp),
                    ) {
                        if (showModels) {
                            LaunchedEffect(Unit) {
                                withFrameNanos { }
                                searchFocusRequester.requestFocus()
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    MyMessageBundle.message("session.model.selector"),
                                    color = DevEcoTheme.foreground,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    if (queryValue.isBlank()) {
                                        controller.models.size.toString()
                                    } else {
                                        "${filteredModels.size}/${controller.models.size}"
                                    },
                                    color = muted,
                                    fontSize = 11.sp,
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            ModelSearchField(
                                query = queryValue,
                                onQueryChange = { newValue ->
                                    queryValue = newValue
                                    hoveredModel = null
                                    // Stay on the selected model when it still matches
                                    // the filter, else land back on the first row.
                                    highlightIndex = filterFor(newValue)
                                        .indexOfFirst { it.id == controller.selectedModel?.id }
                                        .takeIf { it >= 0 } ?: 0
                                },
                                focusRequester = searchFocusRequester,
                                muted = muted,
                                onPreviewKey = handleSearchKeyEvent,
                            )
                            Box(
                                Modifier.heightIn(max = MODEL_LIST_MAX_HEIGHT)
                                    .onSizeChanged { viewportHeightPx = it.height },
                            ) {
                                Column(
                                    Modifier
                                        .verticalScroll(scrollState)
                                        .onSizeChanged { listHeightPx = it.height },
                                ) {
                                    if (filteredModels.isEmpty()) {
                                        val emptyText = if (controller.models.isEmpty()) {
                                            MyMessageBundle.message("composer.model.empty")
                                        } else {
                                            MyMessageBundle.message("composer.model.search.empty")
                                        }
                                        Text(
                                            emptyText,
                                            color = DevEcoTheme.muted,
                                            fontSize = 12.sp,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 8.dp, vertical = 10.dp),
                                        )
                                    } else {
                                        filteredModels.forEachIndexed { index, model ->
                                            val (modelName, providerName) = modelLabelParts(model)
                                            ModelDropdownItem(
                                                text = modelName,
                                                description = providerName,
                                                iconKey = ModelIconKey,
                                                selected = model.id == controller.selectedModel?.id,
                                                highlighted = index == highlight,
                                                onHoverChange = { hovered ->
                                                    if (hovered) {
                                                        highlightIndex = index
                                                        hoveredModel = model
                                                    } else if (hoveredModel?.id == model.id) {
                                                        hoveredModel = null
                                                    }
                                                },
                                                onClick = {
                                                    expanded = false
                                                    controller.selectModel(model.id)
                                                    pendingRefocus = true
                                                },
                                            )
                                        }
                                    }
                                }
                                // Only draw the thumb when the list actually overflows;
                                // otherwise it would render as a full-height gray bar.
                                if (scrollState.maxValue > 0) {
                                    VerticalScrollbar(
                                        adapter = rememberScrollbarAdapter(scrollState),
                                        modifier = Modifier
                                            .align(Alignment.CenterEnd)
                                            .height(with(density) { listHeightPx.toDp() })
                                            .padding(end = 2.dp),
                                        style = ScrollbarStyle(
                                            minimalHeight = 16.dp,
                                            thickness = 6.dp,
                                            shape = RoundedCornerShape(3.dp),
                                            hoverDurationMillis = 300,
                                            unhoverColor = JBColor(0x33000000, 0x33FFFFFF).toComposeColor(),
                                            hoverColor = JBColor(0x66000000, 0x66FFFFFF).toComposeColor(),
                                        ),
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            ModelDropdownItem(
                                text = MyMessageBundle.message("composer.addModel"),
                                iconKey = AddIconKey,
                                highlighted = highlight == filteredModels.size,
                                onHoverChange = { hovered ->
                                    if (hovered) {
                                        highlightIndex = filteredModels.size
                                        hoveredModel = null
                                    }
                                },
                                onClick = openModelSettings,
                            )
                        } else {
                            EffortPickerContent(
                                controller = controller,
                                muted = muted,
                                onModelClick = { showModels = true },
                                onDismiss = {
                                    expanded = false
                                    pendingRefocus = true
                                },
                            )
                        }
                    }
                    if (visibleHoveredModel != null && !detailsOnLeft) {
                        Spacer(Modifier.width(MODEL_DETAILS_GAP))
                        ModelDetailsPane(visibleHoveredModel, muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
    muted: Color,
    onPreviewKey: (KeyEvent) -> Boolean = { false },
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 4.dp)
            .background(DevEcoTheme.inputBackground, RoundedCornerShape(7.dp))
            .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.55f), RoundedCornerShape(7.dp))
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = SearchIconKey,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = muted,
        )
        Spacer(Modifier.width(6.dp))
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 12.sp),
            cursorBrush = SolidColor(DevEcoTheme.accent),
            // focusRequester sits on the focusable BasicTextField itself (not the
            // outer Box, where it would bind to nothing), so requestFocus() works.
            modifier = Modifier.weight(1f).focusRequester(focusRequester).onPreviewKeyEvent(onPreviewKey),
            decorationBox = { innerTextField ->
                Box(Modifier.fillMaxWidth()) {
                    if (query.isEmpty()) {
                        Text(
                            MyMessageBundle.message("composer.model.search.placeholder"),
                            color = muted,
                            fontSize = 12.sp,
                        )
                    }
                    innerTextField()
                }
            },
        )
    }
}

@Composable
internal fun ModelDropdownItem(
    text: String,
    description: String? = null,
    iconKey: PathIconKey? = null,
    selected: Boolean = false,
    highlighted: Boolean = false,
    onHoverChange: (Boolean) -> Unit = {},
    onClick: () -> Unit = {},
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    // Mirror hover into the caller's highlight index so the keyboard cursor
    // follows the mouse: Enter after hovering commits the hovered row, not a
    // stale keyboard position.
    LaunchedEffect(isHovered) { onHoverChange(isHovered) }
    val shape = RoundedCornerShape(7.dp)
    val rowHeight = if (description == null) ADD_MODEL_ROW_HEIGHT else MODEL_ROW_HEIGHT

    Row(
        Modifier.fillMaxWidth()
            .height(rowHeight)
            .clip(shape)
            .hoverable(interactionSource)
            .clickable(interactionSource = interactionSource, indication = null) { onClick() }
            .handCursor()
            .background(
                when {
                    highlighted -> DevEcoTheme.subtleOverlay.copy(alpha = 0.85f)
                    isHovered -> DevEcoTheme.subtleOverlay.copy(alpha = 0.5f)
                    else -> Color.Transparent
                },
            )
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        iconKey?.let {
            Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                Icon(
                    key = it,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = DevEcoTheme.controlIcon,
                )
            }
            Spacer(Modifier.width(7.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                text,
                color = DevEcoTheme.foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!description.isNullOrBlank()) {
                Spacer(Modifier.height(1.dp))
                Text(
                    description,
                    color = DevEcoTheme.muted,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            Icon(
                key = AllIconsKeys.Actions.Checked,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
}

@Composable
private fun ModelDetailsPane(model: ModelChoice, muted: Color) {
    val details = model.details
    Column(
        Modifier.width(MODEL_DETAILS_WIDTH)
            .shadow(8.dp, RoundedCornerShape(12.dp))
            .background(DevEcoTheme.popupBackground, RoundedCornerShape(12.dp))
            .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        val (modelName, providerName) = modelLabelParts(model)
        Text(
            modelName,
            color = DevEcoTheme.foreground,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (providerName.isNotBlank()) {
            Text(
                providerName,
                color = muted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(8.dp))

        if (details == null || details.isEmpty) {
            Text(
                MyMessageBundle.message("composer.model.details.empty"),
                color = muted,
                fontSize = 11.sp,
            )
            return@Column
        }

        listOfNotNull(
            formatTokenLimit(details.contextLimit)?.let {
                MyMessageBundle.message("composer.model.details.context") to it
            },
            formatTokenLimit(details.inputLimit)?.let {
                MyMessageBundle.message("composer.model.details.maxInput") to it
            },
            formatTokenLimit(details.outputLimit)?.let {
                MyMessageBundle.message("composer.model.details.maxOutput") to it
            },
        ).forEach { (label, value) -> ModelDetailRow(label, value, muted) }

        val capabilities = buildList {
            if (details.reasoning) add(MyMessageBundle.message("composer.model.details.reasoning"))
            if (details.toolCall) add(MyMessageBundle.message("composer.model.details.tools"))
            if (details.attachment) add(MyMessageBundle.message("composer.model.details.attachments"))
        }
        if (capabilities.isNotEmpty()) {
            ModelDetailsSection(MyMessageBundle.message("composer.model.details.capabilities"), muted)
            Text(
                capabilities.joinToString(" · "),
                color = DevEcoTheme.foreground,
                fontSize = 10.sp,
                lineHeight = 14.sp,
            )
        }

        if (details.inputModalities.isNotEmpty() || details.outputModalities.isNotEmpty()) {
            ModelDetailsSection(MyMessageBundle.message("composer.model.details.modalities"), muted)
            Text(
                "${details.inputModalities.joinToString(", ")} → ${details.outputModalities.joinToString(", ")}",
                color = DevEcoTheme.foreground,
                fontSize = 10.sp,
                lineHeight = 14.sp,
            )
        }

        details.releaseDate?.takeIf { it.isNotBlank() }?.let {
            ModelDetailsSection(MyMessageBundle.message("composer.model.details.released"), muted)
            Text(
                it,
                color = DevEcoTheme.foreground,
                fontSize = 10.sp,
                lineHeight = 14.sp,
            )
        }
    }
}

@Composable
private fun ModelDetailsSection(title: String, muted: Color) {
    Text(
        title,
        color = muted,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 9.dp, bottom = 3.dp),
    )
}

@Composable
private fun ModelDetailRow(label: String, value: String, muted: Color) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            label,
            color = muted,
            fontSize = 10.sp,
            modifier = Modifier.width(74.dp),
        )
        Text(
            value,
            color = DevEcoTheme.foreground,
            fontSize = 10.sp,
            modifier = Modifier.weight(1f),
        )
    }
}

internal fun formatTokenLimit(value: Long?): String? {
    if (value == null || value <= 0) return null
    if (value >= 1_000_000) {
        val divisor = when {
            value % 1_000_000L == 0L -> 1_000_000L
            value % 1_048_576L == 0L -> 1_048_576L
            else -> 1_000_000L
        }
        return formatTokenUnit(value, divisor, "M")
    }
    if (value >= 1_000) {
        val divisor = when {
            value % 1_000L == 0L -> 1_000L
            value % 1_024L == 0L -> 1_024L
            else -> 1_000L
        }
        return formatTokenUnit(value, divisor, "K")
    }
    return value.toString()
}

private fun formatTokenUnit(value: Long, divisor: Long, suffix: String): String {
    val units = value / divisor.toDouble()
    if (units == units.toLong().toDouble()) return "${units.toLong()}$suffix"
    return String.format("%.1f$suffix", units)
}

internal fun modelLabelParts(model: ModelChoice): Pair<String, String> {
    val separator = model.name.indexOf('/')
    if (separator <= 0 || separator == model.name.lastIndex) {
        return model.name to model.providerId
    }
    return model.name.substring(separator + 1).trim() to model.name.substring(0, separator).trim()
}

internal class DropdownPositionProvider(
    private val endAligned: Boolean = false,
    private val flipOnOverflow: Boolean = false,
    private val preferBelow: Boolean = false,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = if (endAligned) anchorBounds.right - popupContentSize.width else anchorBounds.left
        val aboveY = anchorBounds.top - popupContentSize.height - POPUP_ANCHOR_GAP
        if (!flipOnOverflow) {
            // Original behavior shared by the other composer dropdowns: open
            // above the anchor (may clip off-screen if there is no room above).
            return IntOffset(maxOf(0, x), aboveY)
        }
        // flipOnOverflow: open below when above would clip, and keep the whole
        // popup inside the window on every edge.
        val belowY = anchorBounds.bottom + POPUP_ANCHOR_GAP
        val y = if (preferBelow) {
            if (belowY + popupContentSize.height <= windowSize.height || aboveY < 0) belowY else aboveY
        } else if (aboveY < 0) {
            belowY
        } else {
            aboveY
        }
        return IntOffset(
            x.coerceIn(0, maxOf(0, windowSize.width - popupContentSize.width)),
            y.coerceIn(0, maxOf(0, windowSize.height - popupContentSize.height)),
        )
    }
}

internal fun modelDetailsOpenOnLeft(
    anchorLeft: Int,
    windowWidth: Int,
    listWidth: Int,
    detailsExtent: Int,
): Boolean {
    val listLeft = anchorLeft.coerceIn(0, maxOf(0, windowWidth - listWidth))
    return listLeft + listWidth + detailsExtent > windowWidth
}

internal fun modelPopupPlacesAbove(anchorTop: Int, listHeight: Int): Boolean =
    anchorTop >= listHeight + POPUP_ANCHOR_GAP

internal class ModelSelectorPositionProvider(
    private val listWidth: Int,
    private val detailsExtent: Int = 0,
    private val detailsOnLeft: Boolean = false,
    private val listHeight: Int? = null,
    private val placeAbove: Boolean = true,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val listLeft = anchorBounds.left.coerceIn(0, maxOf(0, windowSize.width - listWidth))
        val x = if (detailsOnLeft) {
            listLeft - detailsExtent
        } else {
            listLeft
        }
        val maxX = maxOf(0, windowSize.width - listWidth - detailsExtent)
        val aboveY = anchorBounds.top - (listHeight ?: popupContentSize.height) - POPUP_ANCHOR_GAP
        val y = if (placeAbove) aboveY else anchorBounds.bottom + POPUP_ANCHOR_GAP
        return IntOffset(
            x.coerceIn(0, maxX),
            if (placeAbove && listHeight != null) y else y.coerceIn(0, maxOf(0, windowSize.height - popupContentSize.height)),
        )
    }
}
