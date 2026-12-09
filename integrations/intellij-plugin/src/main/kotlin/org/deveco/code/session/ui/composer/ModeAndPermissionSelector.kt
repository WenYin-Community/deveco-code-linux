package org.deveco.code.session.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.intellij.ui.JBColor
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.platform.LocalComposePanel
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.PermissionMode
import org.deveco.code.session.ui.messages.DropdownIconKey
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private fun themedIcon(name: String) = PathIconKey(
    if (JBColor.isBright()) "/icons/$name-light.svg" else "/icons/$name-dark.svg",
    DevEcoTheme::class.java,
)

private val PermissionRecommendedIconKey = themedIcon("permission-recommended")
private val PermissionDefaultIconKey = themedIcon("permission-default")
internal val PermissionAutoIconKey = themedIcon("permission-auto")
private val ModeBuildIconKey = themedIcon("mode-build")
private val ModePlanIconKey = themedIcon("mode-plan")
private val ModeAskIconKey = themedIcon("mode-ask")
private val ModeGoalIconKey = themedIcon("mode-goal")
private val ModeGenericIconKey = PathIconKey("/icons/mode-generic.svg", DevEcoTheme::class.java)

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun ModeSelector(
    controller: SessionController,
    muted: Color,
    inputFocusRequester: FocusRequester,
    showLabel: Boolean = true,
    showChevron: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val enabled = controller.modes.isNotEmpty()
    val label = controller.selectedMode?.name?.replaceFirstChar { it.uppercase() }
        ?: MyMessageBundle.message("session.mode.loading")

    // Same refocus contract as ModelSelector: the focusable popup steals focus
    // from the prompt input, and focus must be handed back only after the
    // popup has fully left composition or the input's IME stops engaging.
    var pendingRefocus by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (!expanded && pendingRefocus) {
            pendingRefocus = false
            withFrameNanos { }
            withFrameNanos { }
            inputFocusRequester.requestFocus()
        }
    }

    Box {
        Tooltip(
            tooltip = { Text(MyMessageBundle.message("session.mode.selector"), fontSize = 12.sp) },
        ) {
            Row(
            Modifier.clip(RoundedCornerShape(7.dp))
                .background(
                    when {
                        expanded -> DevEcoTheme.subtleOverlay.copy(alpha = 0.9f)
                        hovered -> DevEcoTheme.subtleOverlay.copy(alpha = 0.65f)
                        else -> Color.Transparent
                    },
                )
                .clickable(
                    enabled = enabled,
                    interactionSource = interactionSource,
                    indication = null,
                ) { expanded = true }
                .handCursor(enabled = enabled)
                .widthIn(
                    min = when {
                        showLabel -> 64.dp
                        showChevron -> 44.dp
                        else -> 24.dp
                    },
                )
                .padding(
                    horizontal = when {
                        showLabel -> 7.dp
                        showChevron -> 6.dp
                        else -> 4.dp
                    },
                    vertical = 5.dp,
                ),
            horizontalArrangement = if (!showLabel && !showChevron) Arrangement.Center else Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            controller.selectedMode?.let { mode ->
                Icon(
                    key = modeIconKey(mode.id, mode.name),
                    contentDescription = if (showLabel) null else label,
                    modifier = Modifier.size(16.dp),
                    tint = DevEcoTheme.controlIcon,
                )
            }
            if (showLabel) {
                Spacer(Modifier.width(3.dp))
                Text(
                    label,
                    color = if (enabled) Color.Unspecified else muted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 180.dp),
                )
            }
            if (showChevron) {
                Spacer(Modifier.width(6.dp))
                Icon(
                    key = DropdownIconKey,
                    contentDescription = MyMessageBundle.message("session.mode.selector"),
                    modifier = Modifier.size(12.dp).rotate(if (expanded) 180f else 0f),
                )
            }
            }
        }

        if (expanded && enabled) {
            // Highlight starts on the selected mode so Enter right after
            // opening keeps the current selection. Recomputed per popup open
            // (this block leaves composition while collapsed) and clamped on
            // read so an async modes refresh can't leave it out of range.
            var highlightIndex by remember {
                mutableStateOf(controller.modes.indexOfFirst { it.id == controller.selectedMode?.id }.takeIf { it >= 0 } ?: 0)
            }
            val highlight = highlightIndex.coerceIn(0, controller.modes.lastIndex)
            val popupFocusRequester = remember { FocusRequester() }

            // Grab keyboard focus for the popup one frame after it shows, once
            // the Column is attached, so the arrow keys reach the handler
            // without a click.
            LaunchedEffect(Unit) {
                withFrameNanos { }
                popupFocusRequester.requestFocus()
            }

            // Same interception pattern as ModelSelector's search field:
            // plain arrow keys and Enter only; keys pass through whenever a
            // modifier is held.
            val handleKeyEvent = { event: KeyEvent ->
                if (event.type != KeyEventType.KeyDown ||
                    event.isCtrlPressed || event.isMetaPressed || event.isAltPressed || event.isShiftPressed
                ) {
                    false
                } else {
                    when (event.key) {
                        Key.DirectionUp -> {
                            highlightIndex = (highlight + controller.modes.size - 1) % controller.modes.size
                            true
                        }
                        Key.DirectionDown -> {
                            highlightIndex = (highlight + 1) % controller.modes.size
                            true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            controller.modes.getOrNull(highlight)?.let { mode ->
                                expanded = false
                                if (mode.id != controller.selectedMode?.id) controller.selectMode(mode.id)
                            }
                            pendingRefocus = true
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
                popupPositionProvider = DropdownPositionProvider(endAligned = false, flipOnOverflow = true),
                onDismissRequest = {
                    expanded = false
                    pendingRefocus = true
                },
                properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
            ) {
                Column(
                    Modifier
                        .width(320.dp)
                        .shadow(8.dp, RoundedCornerShape(12.dp))
                        .background(DevEcoTheme.popupBackground, RoundedCornerShape(12.dp))
                        .border(
                            1.dp,
                            DevEcoTheme.popupBorder.copy(alpha = 0.55f),
                            RoundedCornerShape(12.dp),
                        )
                        .focusRequester(popupFocusRequester)
                        .onPreviewKeyEvent(handleKeyEvent)
                        .focusable()
                        .padding(6.dp),
                ) {
                    Text(
                        MyMessageBundle.message("composer.mode.title"),
                        color = DevEcoTheme.foreground,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 1.dp),
                    )
                    Spacer(Modifier.height(2.dp))
                    controller.modes.forEachIndexed { index, mode ->
                        val displayName = mode.name.replaceFirstChar { it.uppercase() }
                        val isSelected = mode.id == controller.selectedMode?.id
                        ModeOptionRow(
                            title = displayName,
                            description = MyMessageBundle.message(modeDescriptionKey(mode.id, mode.name)),
                            iconKey = modeIconKey(mode.id, mode.name),
                            selected = isSelected,
                            highlighted = index == highlight,
                            muted = muted,
                            // Mirror hover into the keyboard highlight so Enter
                            // after hovering commits the hovered row.
                            onHoverChange = { itemHovered -> if (itemHovered) highlightIndex = index },
                            onClick = {
                                expanded = false
                                controller.selectMode(mode.id)
                                pendingRefocus = true
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeOptionRow(
    title: String,
    description: String,
    iconKey: PathIconKey,
    selected: Boolean,
    highlighted: Boolean,
    muted: Color,
    onHoverChange: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    LaunchedEffect(hovered) { onHoverChange(hovered) }
    val shape = RoundedCornerShape(7.dp)

    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .hoverable(interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .handCursor()
            .background(
                when {
                    highlighted -> DevEcoTheme.subtleOverlay.copy(alpha = 0.85f)
                    hovered -> DevEcoTheme.subtleOverlay.copy(alpha = 0.5f)
                    else -> Color.Transparent
                },
            )
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = iconKey,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = DevEcoTheme.controlIcon,
            )
        }
        Spacer(Modifier.width(7.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = DevEcoTheme.foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(1.dp))
            Text(
                description,
                color = muted,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            Icon(
                key = AllIconsKeys.Actions.Checked,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = muted,
            )
        }
    }
}

private fun modeDescriptionKey(id: String, name: String): String =
    when (modeKind(id, name)) {
        "build" -> "composer.mode.build.desc"
        "plan" -> "composer.mode.plan.desc"
        "ask" -> "composer.mode.ask.desc"
        "goal" -> "composer.mode.goal.desc"
        else -> "composer.mode.generic.desc"
    }

private fun modeIconKey(id: String, name: String): PathIconKey =
    when (modeKind(id, name)) {
        "build" -> ModeBuildIconKey
        "plan" -> ModePlanIconKey
        "ask" -> ModeAskIconKey
        "goal" -> ModeGoalIconKey
        else -> ModeGenericIconKey
    }

private fun modeKind(id: String, name: String): String? {
    val value = "$id $name".lowercase()
    return listOf("build", "plan", "ask", "goal").firstOrNull { value.contains(it) }
}

private fun permissionIconKey(mode: PermissionMode): PathIconKey =
    when (mode) {
        PermissionMode.SANDBOX -> PermissionDefaultIconKey
        PermissionMode.AUTO -> PermissionAutoIconKey
        PermissionMode.RECOMMENDED -> PermissionRecommendedIconKey
    }

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun PermissionSelector(
    controller: SessionController,
    muted: Color,
    inputFocusRequester: FocusRequester,
    showLabel: Boolean = true,
    showChevron: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val mode = controller.permissionMode
    val fullAccessMode = PermissionMode.AUTO
    val normalizedMode = if (mode == fullAccessMode) fullAccessMode else PermissionMode.RECOMMENDED
    val fullAccess = normalizedMode == fullAccessMode
    val warningColor = JBColor(0xC2410C, 0xE7A277).toComposeColor()
    val shape = RoundedCornerShape(7.dp)
    val options = remember { listOf(PermissionMode.RECOMMENDED, fullAccessMode) }
    val permissionLabel = MyMessageBundle.message(
        if (fullAccess) "composer.permission.full" else "composer.permission.request",
    )
    val composePanel = LocalComposePanel.current
    var confirmFullAccess by remember { mutableStateOf(false) }

    var pendingRefocus by remember { mutableStateOf(false) }
    LaunchedEffect(expanded, pendingRefocus) {
        if (!expanded && pendingRefocus) {
            pendingRefocus = false
            withFrameNanos { }
            withFrameNanos { }
            inputFocusRequester.requestFocus()
        }
    }
    LaunchedEffect(confirmFullAccess, composePanel) {
        if (!confirmFullAccess) return@LaunchedEffect
        val host = composePanel ?: return@LaunchedEffect
        withFrameNanos { }
        withFrameNanos { }
        showFullAccessConfirmation(
            host = host,
            onConfirm = {
                controller.selectPermissionMode(fullAccessMode)
                confirmFullAccess = false
                pendingRefocus = true
            },
            onCancel = {
                confirmFullAccess = false
                pendingRefocus = true
            },
        )
    }

    fun commit(option: PermissionMode) {
        expanded = false
        if (option == fullAccessMode && controller.permissionMode != fullAccessMode && composePanel != null) {
            confirmFullAccess = true
            return
        }
        controller.selectPermissionMode(option)
        pendingRefocus = true
    }

    Box {
        Tooltip(
            tooltip = { Text(MyMessageBundle.message("composer.permission.change"), fontSize = 12.sp) },
        ) {
            Row(
                Modifier
                    .clip(shape)
                    .background(
                        when {
                            expanded -> DevEcoTheme.subtleOverlay.copy(alpha = 0.9f)
                            hovered -> DevEcoTheme.subtleOverlay.copy(alpha = 0.65f)
                            else -> Color.Transparent
                        },
                    )
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                    ) { expanded = true }
                    .handCursor()
                    .widthIn(
                        min = when {
                            showLabel -> 0.dp
                            showChevron -> 44.dp
                            else -> 24.dp
                        },
                    )
                    .padding(
                        horizontal = when {
                            showLabel -> 7.dp
                            showChevron -> 6.dp
                            else -> 4.dp
                        },
                        vertical = 5.dp,
                    ),
                horizontalArrangement = if (showLabel || showChevron) Arrangement.Start else Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    key = permissionIconKey(normalizedMode),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (fullAccess) warningColor else DevEcoTheme.controlIcon,
                )
                if (showLabel) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        permissionLabel,
                        color = if (fullAccess) warningColor else DevEcoTheme.foreground,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (showChevron) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        key = DropdownIconKey,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp).rotate(if (expanded) 180f else 0f),
                    )
                }
            }
        }

        if (expanded) {
            var highlightIndex by remember {
                mutableStateOf(options.indexOf(normalizedMode).coerceAtLeast(0))
            }
            val highlight = highlightIndex.coerceIn(0, options.lastIndex)
            val popupFocusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                withFrameNanos { }
                popupFocusRequester.requestFocus()
            }

            val handleKeyEvent = { event: KeyEvent ->
                if (event.type != KeyEventType.KeyDown ||
                    event.isCtrlPressed || event.isMetaPressed || event.isAltPressed || event.isShiftPressed
                ) {
                    false
                } else {
                    when (event.key) {
                        Key.DirectionUp -> {
                            highlightIndex = (highlight - 1 + options.size) % options.size
                            true
                        }
                        Key.DirectionDown -> {
                            highlightIndex = (highlight + 1) % options.size
                            true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            commit(options[highlight])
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
                popupPositionProvider = DropdownPositionProvider(endAligned = false, flipOnOverflow = true),
                onDismissRequest = {
                    expanded = false
                    pendingRefocus = true
                },
                properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
            ) {
                Column(
                    Modifier
                        .width(320.dp)
                        .shadow(8.dp, RoundedCornerShape(12.dp))
                        .background(DevEcoTheme.popupBackground, RoundedCornerShape(12.dp))
                        .border(
                            1.dp,
                            DevEcoTheme.popupBorder.copy(alpha = 0.55f),
                            RoundedCornerShape(12.dp),
                        )
                        .focusRequester(popupFocusRequester)
                        .onPreviewKeyEvent(handleKeyEvent)
                        .focusable()
                        .padding(6.dp),
                ) {
                    Text(
                        MyMessageBundle.message("composer.permission.title"),
                        color = DevEcoTheme.foreground,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 1.dp),
                    )
                    Spacer(Modifier.height(2.dp))
                    options.forEachIndexed { index, option ->
                        PermissionOptionRow(
                            title = MyMessageBundle.message(
                                if (option == fullAccessMode) {
                                    "composer.permission.full"
                                } else {
                                    "composer.permission.request"
                                }
                            ),
                            description = MyMessageBundle.message(
                                if (option == fullAccessMode) {
                                    "composer.permission.full.desc"
                                } else {
                                    "composer.permission.request.desc"
                                }
                            ),
                            fullAccess = option == fullAccessMode,
                            iconKey = permissionIconKey(option),
                            selected = normalizedMode == option,
                            highlighted = index == highlight,
                            muted = muted,
                            warningColor = warningColor,
                            onHoverChange = { isHovered -> if (isHovered) highlightIndex = index },
                            onClick = { commit(option) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionOptionRow(
    title: String,
    description: String,
    fullAccess: Boolean,
    iconKey: PathIconKey,
    selected: Boolean,
    highlighted: Boolean,
    muted: Color,
    warningColor: Color,
    onHoverChange: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    LaunchedEffect(hovered) { onHoverChange(hovered) }
    val shape = RoundedCornerShape(7.dp)
    val titleColor = if (fullAccess) warningColor else DevEcoTheme.foreground
    val descriptionColor = if (fullAccess) warningColor.copy(alpha = 0.78f) else muted

    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .hoverable(interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .handCursor()
            .background(
                when {
                    highlighted -> DevEcoTheme.subtleOverlay.copy(alpha = 0.85f)
                    hovered -> DevEcoTheme.subtleOverlay.copy(alpha = 0.5f)
                    else -> Color.Transparent
                },
            )
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = iconKey,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = if (fullAccess) warningColor else DevEcoTheme.controlIcon,
            )
        }
        Spacer(Modifier.width(7.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = titleColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(1.dp))
            Text(
                description,
                color = descriptionColor,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            Icon(
                key = AllIconsKeys.Actions.Checked,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = if (fullAccess) warningColor else muted,
            )
        }
    }
}
