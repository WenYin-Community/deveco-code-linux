package org.deveco.code.session.ui.messages

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.TurnTerminalStatus
import org.deveco.code.session.model.isCreditExhaustedError
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.ui.OrbitingLoadingIndicator
import org.deveco.code.util.AnchorPopupPositionProvider
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.markdown.extensions.LocalMarkdownBlockRenderer
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val CheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)
private val CopyIconKey = PathIconKey("/icons/copy-light.svg", DevEcoTheme::class.java)
internal const val COPIED_INDICATOR_MS = 1500L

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
                onUrlClick = onOpenUrl,
            )
        }
        val lastCode = remember(item.text) { lastCodeBlock(item.text) }
        if (item.isComplete && lastCode != null) {
            LastCodeBlockCopyAction(lastCode)
        }
    }
}

@Composable
private fun LastCodeBlockCopyAction(code: String) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_INDICATOR_MS)
            copied = false
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (copied) {
            Text(
                text = MyMessageBundle.message("codeblock.copied"),
                color = DevEcoTheme.mutedGray,
                fontSize = 11.sp,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
        Row(
            modifier = Modifier
                .height(24.dp)
                .clip(RoundedCornerShape(4.dp))
                .clickable {
                    clipboardManager.setText(AnnotatedString(code))
                    copied = true
                }
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                key = if (copied) CheckmarkIconKey else CopyIconKey,
                contentDescription = MyMessageBundle.message("codeblock.copy.last"),
                tint = if (copied) DevEcoTheme.green else DevEcoTheme.mutedGray,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = MyMessageBundle.message("codeblock.copy.last"),
                color = DevEcoTheme.mutedGray,
                fontSize = 11.sp,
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
    undoInProgress: Boolean = false,
    turnChangeUndone: Boolean = false,
    onOpenChanges: ((String?) -> Unit)? = null,
    onOpenUrl: (String) -> Unit = {},
) {
    Column(modifier.fillMaxWidth()) {
        if (status?.errorText != null) {
            if (isCreditExhaustedError(status.errorText, status.creditExhausted)) {
                CreditExhaustedItem(controller, status.creditMessage)
            } else {
                Text(
                    status.errorText,
                    color = muted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(2.dp))
            }
        }
        TurnChangeCard(
            changes = turnChanges,
            onUndo = onUndoChanges,
            undoing = undoInProgress,
            undone = turnChangeUndone,
            onOpen = onOpenChanges,
        )
        AiMessageActions(
            item = item,
            controller = controller,
            status = status,
            muted = muted,
            onFork = onFork,
        )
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
    val durationMs = item?.let { (it.completedAt - it.createdAt).coerceAtLeast(0L) } ?: 0L

    // Single row layout: copy + timestamp
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        if (copyText != null) {
            CopyActionButtons(copyText, muted)
            Spacer(Modifier.width(8.dp))
        }
        // FeedbackActionButtons (like/dislike/report) hidden — keeping layout intact.
        val canFork = item?.isComplete == true
        if (canFork && onFork != null) {
            MessageActionsMenu(muted, onFork)
            Spacer(Modifier.width(8.dp))
        }
        if (durationMs > 0) {
            Text(
                text = MessageTimeFormatter.formatDuration(durationMs),
                color = muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.width(10.dp))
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
            LaunchedEffect(timestampHovered) {
                if (timestampHovered) {
                    delay(300L)
                    hoverDebounced = true
                } else {
                    hoverDebounced = false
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
                targetValue = if (hoverDebounced) 1f else 0f,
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
                    fontFamily = FontFamily.Monospace,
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
private fun CopyActionButtons(
    copyText: () -> String,
    muted: Color,
) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    ActionButton(
        onClick = {
            clipboardManager.setText(AnnotatedString(copyText()))
            copied = true
        },
        tint = muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
        hoverTint = DevEcoTheme.linkAccent,
        hoverBackground = DevEcoTheme.copyActionHoverBackground,
        tooltipText = MyMessageBundle.message("message.tooltip.copy"),
    ) { _ ->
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
    undoing: Boolean,
    undone: Boolean,
    onOpen: ((String?) -> Unit)?,
) {
    if (changes.isEmpty()) return
    var expanded by remember(changes) { mutableStateOf(changes.size <= 1) }
    val additions = changes.sumOf { it.additions.coerceAtLeast(0) }
    val deletions = changes.sumOf { it.deletions.coerceAtLeast(0) }

    Column(
        Modifier.fillMaxWidth()
            .padding(bottom = 4.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(DevEcoTheme.popupBackground.copy(alpha = 0.55f))
            .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.8f), RoundedCornerShape(7.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            if (changes.size > 1) {
                Box(
                    Modifier.size(20.dp).clip(RoundedCornerShape(4.dp)).clickable { expanded = !expanded },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        key = if (expanded) AllIconsKeys.General.ChevronDown else AllIconsKeys.General.ChevronRight,
                        contentDescription = null,
                        tint = DevEcoTheme.foreground.copy(alpha = 0.82f),
                        modifier = Modifier.size(12.dp),
                    )
                }
                Spacer(Modifier.width(5.dp))
            }
            Icon(
                key = DevEcoIcons.iconKey("panel-changes"),
                contentDescription = null,
                tint = DevEcoTheme.foreground.copy(alpha = 0.82f),
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = if (changes.size == 1) {
                    changes[0].name
                } else {
                    MyMessageBundle.message("session.turn.changes.files", changes.size)
                },
                color = DevEcoTheme.foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            if (!undone) {
                if (additions > 0) {
                    Text(
                        "+$additions",
                        color = DevEcoTheme.lineDiffAdded,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (additions > 0 && deletions > 0) Spacer(Modifier.width(5.dp))
                if (deletions > 0) {
                    Text(
                        "-$deletions",
                        color = DevEcoTheme.lineDiffRemoved,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            if (undone) {
                TurnTextAction(
                    MyMessageBundle.message("session.turn.changes.undone"),
                    DevEcoTheme.foreground.copy(alpha = 0.82f),
                    enabled = false,
                ) {}
            } else if (onUndo != null) {
                TurnTextAction(
                    if (undoing) {
                        MyMessageBundle.message("session.turn.changes.reverting")
                    } else {
                        MyMessageBundle.message("session.turn.changes.revert")
                    },
                    DevEcoTheme.foreground.copy(alpha = 0.82f),
                    danger = true,
                    enabled = !undoing,
                    busy = undoing,
                    onClick = onUndo,
                )
            }
            if (onOpen != null) {
                if (onUndo != null || undone) Spacer(Modifier.width(6.dp))
                TurnTextAction(
                    MyMessageBundle.message("session.turn.changes.view"),
                    DevEcoTheme.foreground.copy(alpha = 0.82f),
                ) {
                    onOpen(changes.firstOrNull()?.path)
                }
            }
        }
        if (expanded && changes.size > 1) {
            Spacer(Modifier.height(4.dp))
            Column(Modifier.fillMaxWidth()) {
                changes.forEach { change ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                            .clickable(enabled = onOpen != null) { onOpen?.invoke(change.path) }
                            .padding(start = 21.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (change.directory.isBlank()) change.name else "${change.directory}/${change.name}",
                            color = DevEcoTheme.foreground.copy(alpha = 0.86f),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        if (!undone) {
                            if (change.additions > 0) {
                                Text(
                                    "+${change.additions}",
                                    color = DevEcoTheme.lineDiffAdded,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            if (change.additions > 0 && change.deletions > 0) Spacer(Modifier.width(4.dp))
                            if (change.deletions > 0) {
                                Text(
                                    "-${change.deletions}",
                                    color = DevEcoTheme.lineDiffRemoved,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TurnTextAction(
    text: String,
    muted: Color,
    danger: Boolean = false,
    enabled: Boolean = true,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val accent = if (danger) DevEcoTheme.danger else DevEcoTheme.linkAccent
    val background by animateColorAsState(
        targetValue = when {
            busy -> accent.copy(alpha = 0.16f)
            pressed -> accent.copy(alpha = 0.26f)
            hovered -> accent.copy(alpha = 0.12f)
            else -> Color.Transparent
        },
        animationSpec = tween(90),
        label = "turnActionBackground",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            busy -> accent
            !enabled -> muted.copy(alpha = 0.5f)
            hovered || pressed -> accent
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
private fun MessageActionsMenu(muted: Color, onFork: () -> Unit) {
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
            tint = muted,
            hoverTint = DevEcoTheme.linkAccent,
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
            val provider = remember { AnchorPopupPositionProvider(preferAbove = true, alignEnd = true) }
            Popup(
                popupPositionProvider = provider,
                onDismissRequest = closeMenu,
                properties = PopupProperties(
                    focusable = true,
                    dismissOnBackPress = true,
                    dismissOnClickOutside = true,
                ),
            ) {
                DisableSelection {
                    Column(
                        Modifier
                            .width(IntrinsicSize.Max)
                            .widthIn(min = 132.dp, max = 240.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(DevEcoTheme.popupBackground)
                            .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(8.dp))
                            .padding(vertical = 4.dp),
                    ) {
                        MenuEntry(MyMessageBundle.message("message.menu.fork"), muted) {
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
    contentDescription: String? = tooltipText,
    hoverBackground: Color? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable (Color) -> Unit,
) {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val bgColor = if (enabled && (hovered || focused)) {
        hoverBackground ?: hoverTint.copy(alpha = 0.12f)
    } else {
        Color.Transparent
    }
    val contentColor = when {
        !enabled -> tint.copy(alpha = 0.4f)
        hovered || focused -> hoverTint
        else -> tint
    }
    val button = @Composable {
        Box(
            Modifier
                .size(DevEcoTheme.actionButtonSize.dp)
                .clip(RoundedCornerShape(DevEcoTheme.actionButtonRadius.dp))
                .background(bgColor)
                .hoverable(source, enabled = enabled)
                .focusable(enabled = enabled, interactionSource = source)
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
    // Platform-native tooltip: Jewel's IntUi bridge feeds it the IDE's own show
    // delays, ToolTip.* colors and corner radius, so timing, placement and look
    // match the Swing tooltips elsewhere in the IDE.
    if (enabled && tooltipText != null) {
        Tooltip(tooltip = { Text(tooltipText, fontSize = 12.sp) }) { button() }
    } else {
        button()
    }
}
