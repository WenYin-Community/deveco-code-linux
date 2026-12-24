package org.deveco.code.session.ui.messages

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.TurnTerminalStatus
import org.deveco.code.session.model.isCreditExhaustedError
import org.deveco.code.session.model.SESSION_FIND_TURN_CHANGE_ERROR_RUN
import org.deveco.code.session.model.SESSION_FIND_TURN_CHANGE_RUN
import org.deveco.code.session.model.SESSION_FIND_TURN_ERROR_RUN
import org.deveco.code.session.model.sessionFindIndexedRun
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.DiffCounts
import org.deveco.code.session.panel.PanelDivider
import org.deveco.code.session.panel.PanelTextButton
import org.deveco.code.session.panel.panelBackground
import org.deveco.code.session.panel.panelPath
import org.deveco.code.session.panel.turnChangeRevertBlockedKey
import org.deveco.code.session.ui.LocalSessionFindItemId
import org.deveco.code.session.ui.LocalSessionFindState
import org.deveco.code.session.ui.OrbitingLoadingIndicator
import org.deveco.code.session.ui.addFindHighlights
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.selectionMiddleEllipsisBlock
import org.deveco.code.session.ui.selection.turnChangesErrorKey
import org.deveco.code.session.ui.selection.turnChangesFileKey
import org.deveco.code.session.ui.selection.turnChangesTitleKey
import org.deveco.code.session.ui.selection.turnErrorKey
import org.deveco.code.util.AnchorPopupPositionProvider
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val CheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)
internal const val COPIED_INDICATOR_MS = 1500L

internal fun turnChangesTitle(count: Int): String =
    MyMessageBundle.message("session.turn.changes.files", count)

@Composable
internal fun AgentMessage(
    item: ConversationItem.Assistant.Text,
    onOpenUrl: (String) -> Unit = {},
) {
    Column(
        Modifier.fillMaxWidth(),
    ) {
        if (item.text.isNotBlank()) {
            MarkdownWithCodeBlocks(
                text = item.text,
                modifier = Modifier.fillMaxWidth(),
                streaming = item.state is AssistantContentState.Streaming,
                onUrlClick = onOpenUrl,
            )
        }
    }
}

@Composable
internal fun TurnFooter(
    item: ConversationItem.Assistant.Text?,
    controller: SessionController?,
    status: TurnTerminalStatus?,
    muted: Color,
    modifier: Modifier = Modifier,
    turnChanges: List<ChangeEntry> = emptyList(),
    onFork: (() -> Unit)? = null,
    onUndoChanges: (() -> Unit)? = null,
    onRedoChanges: (() -> Unit)? = null,
    undoInProgress: Boolean = false,
    redoInProgress: Boolean = false,
    turnChangeUndone: Boolean = false,
    turnChangeError: String? = null,
    onOpenChanges: ((String?) -> Unit)? = null,
    basePath: String? = null,
    onOpenUrl: (String) -> Unit = {},
    changeCardModifier: Modifier = Modifier,
    turnChangesExpanded: Boolean? = null,
    onToggleTurnChangesExpanded: (() -> Unit)? = null,
    selectionAnchorId: String? = null,
) {
    val creditExhausted = status?.errorText != null &&
        isCreditExhaustedError(status.errorText, status.creditExhausted)
    Column(modifier.fillMaxWidth()) {
        if (status?.errorText != null && !creditExhausted) {
            val errorLayout = rememberFindHitLayout()
            Text(
                findHighlightedText(status.errorText, SESSION_FIND_TURN_ERROR_RUN),
                color = muted,
                fontSize = 11.sp,
                onTextLayout = { errorLayout.value = it },
                modifier = Modifier
                    .selectionIdentityBlock(selectionAnchorId?.let(::turnErrorKey), errorLayout, status.errorText)
                    .findHitReveal(SESSION_FIND_TURN_ERROR_RUN, errorLayout),
            )
            Spacer(Modifier.height(2.dp))
        }
        TurnChangeCard(
            changes = turnChanges,
            onUndo = onUndoChanges,
            onRedo = onRedoChanges,
            undoing = undoInProgress,
            redoing = redoInProgress,
            undone = turnChangeUndone,
            errorText = turnChangeError,
            onOpen = onOpenChanges,
            basePath = basePath,
            modifier = changeCardModifier,
            expandedOverride = turnChangesExpanded,
            onToggleExpanded = onToggleTurnChangesExpanded,
            selectionAnchorId = selectionAnchorId,
        )
        // Message actions live inside the per-message SelectionContainer. Keep
        // their buttons out of the ancestor selection registrar so a click near
        // text cannot cancel Compose's pointer coroutine or leak selection state.
        DisableSelection {
            AiMessageActions(
                item = item,
                controller = controller,
                status = status,
                muted = muted,
                onFork = onFork,
            )
        }
    }
}

@Composable
internal fun AiMessageActions(
    item: ConversationItem.Assistant.Text?,
    controller: SessionController?,
    status: TurnTerminalStatus?,
    muted: Color,
    modifier: Modifier = Modifier,
    onFork: (() -> Unit)? = null,
) {
    // Copy classification for the turn footer:
    // - a turn with answer body copies the whole turn text;
    // - a turn without body but with a terminal error/log copies that error text;
    // - otherwise (e.g. stopped with no output and no error) no copy button shows.
    val errorCopyText = status?.errorText?.takeIf { it.isNotBlank() }
    val copyText: (() -> String)? = when {
        item != null && item.text.isNotBlank() && controller != null -> ({ controller.turnAgentText(item) })
        errorCopyText != null -> ({ errorCopyText })
        else -> null
    }
    val timestamp = status?.timestamp ?: item?.createdAt ?: 0L
    val dragActive = LocalSelectionDragActive.current
    val actionVisibility = if (dragActive) Modifier.graphicsLayer { alpha = 0f } else Modifier

    // Single row layout: copy + timestamp
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        if (copyText != null) {
            Box(actionVisibility) {
                CopyActionButtons(copyText)
            }
            Spacer(Modifier.width(1.dp))
        }
        // FeedbackActionButtons (like/dislike/report) hidden — keeping layout intact.
        val canFork = item?.isComplete == true
        if (canFork && onFork != null) {
            Box(actionVisibility) {
                MessageActionsMenu(onFork)
            }
            Spacer(Modifier.width(8.dp))
        }
        // Timestamp - always visible. On hover, the relative time ("13分钟前")
        // crossfades into the full timestamp ("2026-10-20 20:05:47") in place;
        // the Box is sized to the wider of the two so the swap never shifts layout.
        if (timestamp > 0) {
            val timestampInteractionSource = remember { MutableInteractionSource() }
            val timestampHovered by timestampInteractionSource.collectIsHoveredAsState()
            // Debounce hover: 300ms delay before showing full timestamp so quick
            // mouse passes don't flicker; exit is immediate.
            var hoverDebounced by remember { mutableStateOf(false) }
            LaunchedEffect(timestampHovered, dragActive) {
                if (dragActive || !timestampHovered) {
                    hoverDebounced = false
                } else {
                    delay(300L)
                    hoverDebounced = true
                }
            }
            var tick by remember { mutableStateOf(0) }

            LaunchedEffect(timestamp) {
                while (true) {
                    delay(60_000L)
                    tick++
                }
            }

            // Keyed on tick so the relative time re-formats every minute; reading
            // tick here (not as a bare statement) registers the snapshot read.
            val now = remember(tick) { System.currentTimeMillis() }

            val timeText = if (status != null) {
                MessageTimeFormatter.formatWithStatus(timestamp, status.status, now)
            } else {
                MessageTimeFormatter.format(timestamp, now)
            }
            val hoverText = if (status != null) {
                MessageTimeFormatter.formatHoverWithStatus(timestamp, status.status)
            } else {
                MessageTimeFormatter.formatHover(timestamp)
            }

            // Crossfade alpha: 0 = relative time, 1 = full timestamp.
            val hoverAlpha by animateFloatAsState(
                targetValue = if (!dragActive && hoverDebounced) 1f else 0f,
                animationSpec = tween(durationMillis = 150),
                label = "timestampHoverAlpha",
            )

            // IntrinsicSize.Max reserves the width of the wider of the two texts,
            // so the Row layout never shifts when the displayed text changes.
            Box(
                modifier = Modifier
                    .width(IntrinsicSize.Max)
                    .height(DevEcoTheme.actionButtonSize.dp)
                    .hoverable(timestampInteractionSource),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    timeText,
                    color = muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.SansSerif,
                    modifier = Modifier
                        .fillMaxHeight()
                        .wrapContentHeight(Alignment.CenterVertically)
                        .graphicsLayer { alpha = 1f - hoverAlpha },
                )
                Text(
                    hoverText,
                    color = muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.SansSerif,
                    modifier = Modifier
                        .fillMaxHeight()
                        .wrapContentHeight(Alignment.CenterVertically)
                        .graphicsLayer { alpha = hoverAlpha },
                )
            }
        }
    }
}

@Composable
private fun CopyActionButtons(copyText: () -> String) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    ActionButton(
        onClick = {
            clipboardManager.setText(AnnotatedString(copyText()))
            copied = true
        },
        tint = DevEcoTheme.messageActionIcon,
        hoverTint = DevEcoTheme.messageActionIcon,
        hoverBackground = DevEcoTheme.copyActionHoverBackground,
        tooltipText = MyMessageBundle.message("message.tooltip.copy"),
    ) { color ->
        if (copied) {
            Icon(
                key = CheckmarkIconKey,
                contentDescription = "Copied",
                tint = DevEcoTheme.green,
                modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
            )
        } else {
            Icon(
                key = DevEcoIcons.iconKey("copy"),
                contentDescription = "Copy",
                tint = color,
                modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
            )
        }
    }

    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_INDICATOR_MS)
            copied = false
        }
    }
}

@Composable
private fun TurnChangeCard(
    changes: List<ChangeEntry>,
    onUndo: (() -> Unit)?,
    onRedo: (() -> Unit)?,
    undoing: Boolean,
    redoing: Boolean,
    undone: Boolean,
    errorText: String?,
    onOpen: ((String?) -> Unit)?,
    basePath: String?,
    modifier: Modifier = Modifier,
    expandedOverride: Boolean? = null,
    onToggleExpanded: (() -> Unit)? = null,
    selectionAnchorId: String? = null,
) {
    if (changes.isEmpty()) return
    var internalExpanded by remember(changes) { mutableStateOf(false) }
    val expanded = expandedOverride ?: internalExpanded
    val toggleExpanded = {
        if (onToggleExpanded != null) {
            onToggleExpanded()
        } else {
            internalExpanded = !internalExpanded
        }
    }
    // An unknown count is not a zero count: summing it as 0 would report a
    // changed file as unchanged. Such a card shows no numbers at all.
    val countsKnown = changes.all { it.additions >= 0 && it.deletions >= 0 }
    val additions = changes.sumOf { it.additions.coerceAtLeast(0) }
    val deletions = changes.sumOf { it.deletions.coerceAtLeast(0) }
    // Revert writes every file of the turn as one group, so one file without a
    // reversible state disables the whole action and names the reason.
    val blockedReason = turnChangeRevertBlockedKey(changes)?.let(MyMessageBundle::message)
    val dragActive = LocalSelectionDragActive.current
    val shape = RoundedCornerShape(12.dp)
    val visibleChanges = visibleTurnChanges(changes, expanded)

    Column(
        modifier.fillMaxWidth()
            .padding(bottom = 4.dp)
            .clip(shape)
            .background(panelBackground)
            .border(1.dp, DevEcoTheme.lightOverlay.copy(alpha = 0.5f), shape),
    ) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(DevEcoTheme.subtleOverlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    DevEcoIcons.iconKey("panel-changes"),
                    null,
                    Modifier.size(20.dp),
                    tint = DevEcoTheme.foreground.copy(alpha = 0.82f),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                val titleText = turnChangesTitle(changes.size)
                val titleLayout = rememberFindHitLayout()
                Text(
                    titleText,
                    color = DevEcoTheme.foreground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { titleLayout.value = it },
                    modifier = Modifier.selectionIdentityBlock(
                        selectionAnchorId?.let(::turnChangesTitleKey),
                        titleLayout,
                        titleText,
                    ),
                )
                if (!undone) {
                    if (countsKnown) {
                        Spacer(Modifier.height(3.dp))
                        Row { DiffCounts(additions, deletions, fontSize = 12.sp) }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (undone) {
                    if (onRedo != null) {
                        TurnTextAction(
                            if (redoing) {
                                MyMessageBundle.message("session.turn.changes.redoing")
                            } else {
                                MyMessageBundle.message("session.turn.changes.redo")
                            },
                            DevEcoTheme.foreground.copy(alpha = 0.82f),
                            enabled = !redoing && blockedReason == null,
                            busy = redoing,
                            icon = if (redoing) null else AllIconsKeys.Actions.Rollback,
                            onClick = onRedo,
                        )
                    }
                } else if (onUndo != null) {
                    TurnTextAction(
                        if (undoing) {
                            MyMessageBundle.message("session.turn.changes.reverting")
                        } else {
                            MyMessageBundle.message("session.turn.changes.revert")
                        },
                        DevEcoTheme.foreground.copy(alpha = 0.82f),
                        danger = true,
                        enabled = !undoing && blockedReason == null,
                        busy = undoing,
                        icon = if (undoing) null else AllIconsKeys.Actions.Rollback,
                        onClick = onUndo,
                    )
                }
                if (onOpen != null) {
                    Spacer(Modifier.width(8.dp))
                    PanelTextButton(MyMessageBundle.message("session.turn.changes.view")) {
                        onOpen(changes.firstOrNull()?.path)
                    }
                }
            }
        }
        if (!errorText.isNullOrBlank()) {
            val errorLayout = rememberFindHitLayout()
            Text(
                findHighlightedText(errorText, SESSION_FIND_TURN_CHANGE_ERROR_RUN),
                color = DevEcoTheme.danger,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                onTextLayout = { errorLayout.value = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .selectionIdentityBlock(selectionAnchorId?.let(::turnChangesErrorKey), errorLayout, errorText)
                    .findHitReveal(SESSION_FIND_TURN_CHANGE_ERROR_RUN, errorLayout),
            )
        } else if (blockedReason != null && !undone) {
            Text(
                blockedReason,
                color = DevEcoTheme.muted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        PanelDivider()
        Column(Modifier.animateContentSize(animationSpec = tween(180))) {
            visibleChanges.forEachIndexed { changeIndex, change ->
                val pathRunKey = sessionFindIndexedRun(SESSION_FIND_TURN_CHANGE_RUN, changeIndex)
                val rowInteraction = remember(change.path) { MutableInteractionSource() }
                val rowHovered by rowInteraction.collectIsHoveredAsState()
                Row(
                    Modifier.fillMaxWidth()
                        .height(27.dp)
                        .background(if (rowHovered && !dragActive) DevEcoTheme.hover.copy(alpha = 0.25f) else Color.Transparent)
                        .hoverable(rowInteraction)
                        .clickable(
                            interactionSource = rowInteraction,
                            indication = null,
                            enabled = onOpen != null,
                        ) { onOpen?.invoke(change.path) }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MiddleEllipsisPath(
                        path = panelPath(basePath, change.path),
                        findRunKey = pathRunKey,
                        modifier = Modifier.weight(1f),
                        blockKey = selectionAnchorId?.let { turnChangesFileKey(it, changeIndex) },
                    )
                    Spacer(Modifier.width(12.dp))
                    if (!undone) {
                        Row {
                            DiffCounts(change.additions, change.deletions, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        if (changes.size > 3) {
            PanelDivider()
            Row(
                Modifier.fillMaxWidth()
                    .height(40.dp)
                    .selectionExclusion()
                    .clickable(onClick = toggleExpanded)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (expanded) {
                        MyMessageBundle.message("session.turn.changes.collapse")
                    } else {
                        MyMessageBundle.message("session.turn.changes.showMore", changes.size - 3)
                    },
                    color = DevEcoTheme.foreground.copy(alpha = 0.82f),
                    fontSize = 12.sp,
                )
                Spacer(Modifier.width(6.dp))
                Icon(
                    AllIconsKeys.General.ChevronDown,
                    null,
                    Modifier.size(12.dp).graphicsLayer { rotationZ = if (expanded) 180f else 0f },
                    tint = DevEcoTheme.foreground.copy(alpha = 0.82f),
                )
            }
        }
    }
}

/** The rows a collapsed change card shows; the find scanner reuses this limit. */
internal fun visibleTurnChanges(changes: List<ChangeEntry>, expanded: Boolean): List<ChangeEntry> =
    if (expanded) changes else changes.take(3)

@Composable
private fun MiddleEllipsisPath(
    path: String,
    findRunKey: String,
    modifier: Modifier = Modifier,
    blockKey: String? = null,
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    val pathLayout = rememberFindHitLayout()
    BoxWithConstraints(modifier) {
        val maxWidthPx = with(density) { maxWidth.toPx() }.toInt()
        val displayPath = remember(path, maxWidthPx) {
            middleEllipsisPath(path) { candidate ->
                textMeasurer.measure(
                    candidate,
                    style,
                    constraints = Constraints(maxWidth = Constraints.Infinity),
                ).size.width <= maxWidthPx
            }
        }
        val name = path.substringAfterLast('/')
        val findState = LocalSessionFindState.current
        val findItemId = LocalSessionFindItemId.current
        Text(
            buildAnnotatedString {
                append(displayPath)
                addFindHighlights(
                    name,
                    findState,
                    findItemId,
                    findRunKey,
                    (displayPath.length - name.length).coerceAtLeast(0),
                )
            },
            color = DevEcoTheme.foreground.copy(alpha = 0.86f),
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            onTextLayout = { pathLayout.value = it },
            modifier = Modifier
                .selectionMiddleEllipsisBlock(blockKey, pathLayout, displayPath, path)
                .findHitReveal(findRunKey),
        )
    }
}

/**
 * Middle-ellipsizes [path] without ever shortening its file name. The find
 * scanner searches `change.name`, so keeping the complete name in the painted
 * text is what makes the hit count, highlight and reveal agree. If even the name
 * cannot fit, the name is returned unchanged and the Text clips it.
 */
internal fun middleEllipsisPath(path: String, fits: (String) -> Boolean): String {
    if (fits(path)) return path
    val name = path.substringAfterLast('/')
    if (name.isEmpty() || !fits(name)) return name
    val fileStart = path.length - name.length
    if (fileStart == 0) return name
    val compact = "…$name"
    for (removeCount in 1 until path.length) {
        val prefixEnd = (path.length - removeCount) / 2
        if (prefixEnd >= fileStart) break
        val suffixStart = minOf(prefixEnd + removeCount, fileStart)
        val candidate = path.take(prefixEnd) + "…" + path.substring(suffixStart)
        if (fits(candidate)) return candidate
    }
    return if (fits(compact)) compact else name
}

@Composable
private fun TurnTextAction(
    text: String,
    muted: Color,
    danger: Boolean = false,
    enabled: Boolean = true,
    busy: Boolean = false,
    icon: org.jetbrains.jewel.ui.icon.IconKey? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val dragActive = LocalSelectionDragActive.current
    val accent = if (danger) DevEcoTheme.danger else DevEcoTheme.linkAccent
    val background by animateColorAsState(
        targetValue = when {
            busy -> accent.copy(alpha = 0.16f)
            !dragActive && pressed -> accent.copy(alpha = 0.26f)
            !dragActive && hovered -> accent.copy(alpha = 0.12f)
            else -> Color.Transparent
        },
        animationSpec = tween(90),
        label = "turnActionBackground",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            busy -> accent
            !enabled -> muted.copy(alpha = 0.5f)
            !dragActive && (hovered || pressed) -> accent
            else -> muted
        },
        animationSpec = tween(90),
        label = "turnActionContent",
    )
    Box(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(background)
            .hoverable(interaction, enabled = enabled)
            .selectionExclusion()
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            )
            .semantics { role = Role.Button }
            .padding(horizontal = 5.dp, vertical = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(12.dp), tint = contentColor)
                if (!busy) Spacer(Modifier.width(4.dp))
            }
            if (busy) {
                OrbitingLoadingIndicator(
                    modifier = Modifier.size(10.dp),
                    ringColor = accent,
                    ballColor = accent,
                )
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text,
                color = contentColor,
                fontSize = 11.sp,
            )
        }
    }
}

/**
 * Two-step message actions: the ellipsis only opens the menu, and the menu
 * entry performs the action. The popup is focusable so clicking elsewhere
 * dismisses it. Focus is cleared when opening and closing so the trigger does
 * not keep its focused blue highlight.
 */
@Composable
private fun MessageActionsMenu(onFork: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    // The fork re-binds the chat editor to the new session, which replaces the
    // whole conversation compose tree. Running it in the same frame as the
    // popup's disposal leaves a focusable popup whose host is already gone,
    // and that orphan keeps swallowing every later click. The action is parked
    // until the popup has left composition for one full frame.
    var pendingFork by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val closeMenu = {
        open = false
        focusManager.clearFocus()
    }
    LaunchedEffect(open) {
        if (!open && pendingFork) {
            pendingFork = false
            withFrameNanos { }
            onFork()
        }
    }
    // Everything here lives inside the per-message SelectionContainer. Popups
    // declared inside it (this menu, the trigger's tooltip) render in a separate
    // layout root but still inherit its SelectionRegistrar, so their text nodes
    // subscribe to a registrar whose other nodes are in another tree. When the
    // popup goes away the stale node is unsubscribed on the next pointer flush,
    // and SelectionRegistrar.sort throws "layouts are not part of the same
    // hierarchy" before that cleanup runs, killing the input coroutine and
    // freezing the panel. Cut the registrar off above the trigger so neither
    // the tooltip nor the menu can subscribe.
    DisableSelection {
        Box {
            ActionButton(
                onClick = {
                    if (open) {
                        closeMenu()
                    } else {
                        focusManager.clearFocus()
                        open = true
                    }
                },
                tint = DevEcoTheme.messageActionIcon,
                hoverTint = DevEcoTheme.messageActionIcon,
                hoverBackground = DevEcoTheme.copyActionHoverBackground,
                tooltipText = MyMessageBundle.message("message.menu.more"),
                contentDescription = MyMessageBundle.message("message.menu.more"),
            ) { color ->
                Text(
                    "⋯",
                    color = color,
                    fontSize = 15.sp,
                )
            }
            if (open) {
                // Below the trigger, left edges aligned so the menu hangs to
                // the right of the trigger; flips above only when there is not
                // enough room underneath.
                val provider = remember { AnchorPopupPositionProvider(preferAbove = false, alignEnd = false) }
                Popup(
                    popupPositionProvider = provider,
                    onDismissRequest = closeMenu,
                    properties = PopupProperties(
                        focusable = true,
                        dismissOnBackPress = true,
                        dismissOnClickOutside = true,
                    ),
                ) {
                    Column(
                        Modifier
                            .width(IntrinsicSize.Max)
                            .widthIn(min = 132.dp, max = 240.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(DevEcoTheme.popupBackground)
                            .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(8.dp))
                            .padding(vertical = 4.dp),
                    ) {
                        // Match the reply body's text colour: the muted grey
                        // used for the footer is too dim on the popup surface.
                        MenuEntry(MyMessageBundle.message("message.menu.fork"), DevEcoTheme.foreground) {
                            closeMenu()
                            pendingFork = true
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuEntry(text: String, muted: Color, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier.fillMaxWidth()
            .background(if (hovered) DevEcoTheme.popupBorder.copy(alpha = 0.35f) else Color.Transparent)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text,
            color = muted,
            fontSize = 12.sp,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ActionButton(
    onClick: () -> Unit,
    tint: Color,
    hoverTint: Color,
    enabled: Boolean = true,
    tooltipText: String? = null,
    disabledTooltipText: String? = null,
    contentDescription: String? = tooltipText,
    hoverBackground: Color? = null,
    interactionSource: MutableInteractionSource? = null,
    buttonSize: Dp = DevEcoTheme.actionButtonSize.dp,
    content: @Composable (Color) -> Unit,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val dragActive = LocalSelectionDragActive.current
    val hoverActive = !dragActive && hovered
    val focusActive = !dragActive && focused
    val bgColor = if (enabled && (hoverActive || focusActive)) {
        hoverBackground ?: hoverTint.copy(alpha = 0.12f)
    } else {
        Color.Transparent
    }
    val contentColor = when {
        !enabled -> tint.copy(alpha = 0.4f)
        hoverActive || focusActive -> hoverTint
        else -> tint
    }
    val button = @Composable {
        Box(
            Modifier
                .size(buttonSize)
                .clip(RoundedCornerShape(DevEcoTheme.actionButtonRadius.dp))
                .background(bgColor)
                .hoverable(source, enabled = enabled)
                .focusable(enabled = enabled, interactionSource = source)
                .selectionExclusion()
                .semantics {
                    role = Role.Button
                    contentDescription?.let { this.contentDescription = it }
                }
                .clickable(
                    enabled = enabled,
                    interactionSource = source,
                    indication = null,
                ) {
                    onClick()
                },
            contentAlignment = Alignment.Center,
        ) {
            content(contentColor)
        }
    }
    // Jewel's IntUi bridge feeds this tooltip the IDE's own delays, ToolTip.*
    // colors and corner radius. Panels that sit above SwingPanel interop cannot
    // use it (the tooltip would paint under the tab content), so they pass
    // tooltipText = null and wrap the button in PanelSwingTooltip instead.
    val effectiveTooltip = if (enabled) tooltipText else disabledTooltipText
    if (effectiveTooltip != null && !dragActive) {
        Tooltip(tooltip = { Text(effectiveTooltip, fontSize = 12.sp) }) { button() }
    } else {
        button()
}
}
