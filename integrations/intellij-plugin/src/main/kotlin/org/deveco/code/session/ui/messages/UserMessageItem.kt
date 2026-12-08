package org.deveco.code.session.ui.messages

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.application.ApplicationManager
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.EditingPrompt
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.promptName
import org.deveco.code.session.model.prompt.promptPath
import org.deveco.code.session.ui.composer.ComposerSlashCommand
import org.deveco.code.session.ui.composer.FileReferenceChipRow
import org.deveco.code.session.ui.composer.LocalImagePreview
import org.deveco.code.session.ui.composer.LocalOpenMentionReference
import org.deveco.code.session.ui.composer.MentionKindIcon
import org.deveco.code.session.ui.composer.SlashCommandChip
import org.deveco.code.session.ui.composer.decodeToImageBitmap
import org.deveco.code.session.ui.composer.isMentionContext
import org.deveco.code.session.ui.composer.isNavigableReference
import org.deveco.code.session.ui.composer.mentionContextKind
import org.deveco.code.session.ui.composer.mentionReference
import org.deveco.code.session.ui.composer.resolveMentions
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val CheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)
private const val USER_EDITOR_MAX_WIDTH_DP = 760
private const val USER_EDITOR_MIN_HEIGHT_DP = 63
private const val USER_EDITOR_MAX_HEIGHT_DP = 260
private val UserBubbleShape = RoundedCornerShape(
    topStart = DevEcoTheme.userBubbleRadius.dp,
    topEnd = DevEcoTheme.userBubbleRadius.dp,
    bottomEnd = 0.dp,
    bottomStart = DevEcoTheme.userBubbleRadius.dp,
)

@Composable
internal fun UserMessage(
    item: ConversationItem.User,
    accent: Color,
    background: Color,
    controller: SessionController?,
    onOverlayLift: ((Boolean) -> Unit)? = null,
) {
    // Server-side injections tagged audience=[assistant] are model-facing, not user-facing.
    val command = controller?.let { userCommandChip(item, it.commands) }
    if (item.internalOnly) {
        // Subtask commands still run, but their prompt is expanded for the model.
        // Show the invocation as a chip so the turn keeps a visible user record.
        val sendableSubtask = command != null && controller != null &&
            controller.subtaskCommandNames.any { it.equals(command.name, ignoreCase = true) }
        if (!sendableSubtask) return
    }
    if (controller != null) {
        val editing = controller.editingPrompt?.takeIf { it.sourceLocalId == item.id }
        if (editing != null) {
            InlineUserMessageEditor(item, editing, controller)
            return
        }
    }
    val clipboardManager = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(item.createdAt) {
        while (true) {
            delay(60_000L)
            tick++
        }
    }

    val bubbleInteractionSource = remember { MutableInteractionSource() }
    val isBubbleHovered by bubbleInteractionSource.collectIsHoveredAsState()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.Top,
    ) {
        // Box so the timestamp overlay can be positioned without affecting layout
        Box(
            modifier = Modifier
                .widthIn(max = DevEcoTheme.userBubbleMaxWidth.dp)
                .hoverable(bubbleInteractionSource),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .clip(UserBubbleShape)
                    .background(DevEcoTheme.userBubbleBg)
                    .padding(
                        horizontal = DevEcoTheme.userBubblePaddingH.dp,
                        vertical = DevEcoTheme.userBubblePaddingV.dp,
                    ),
            ) {
                val bodyText = command?.body ?: item.displayText
                val hasBodyText = bodyText.isNotBlank()
                val hasTextAfter = command != null || hasBodyText
                if (item.attachments.isNotEmpty()) {
                    UserAttachmentChips(item.attachments, controller)
                    if (item.fileReferences.isNotEmpty() || hasTextAfter) {
                        Spacer(Modifier.height(6.dp))
                    }
                }
                if (item.fileReferences.isNotEmpty()) {
                    FileReferenceChipRow(
                        fileRefs = item.fileReferences,
                        onRemove = {},
                        onClick = { fileRef ->
                            val line = if (fileRef.hasLineRange) fileRef.startLine - 1 else 0
                            controller?.openFileAtLine(fileRef.path, line)
                        },
                        showRemove = false,
                        modifier = Modifier.then(if (hasTextAfter) Modifier.padding(bottom = 6.dp) else Modifier),
                    )
                }
                // A leading slash command keeps the composer's chip so a sent skill or
                // subagent prompt still reads as a command, not raw "/name" text.
                if (command != null) {
                    SlashCommandChip(ComposerSlashCommand(command.name, command.name, command.icon))
                    if (hasBodyText) Spacer(Modifier.height(6.dp))
                }
                // The task text stays plain: no markdown rendering, so typed line
                // breaks and log/path content show exactly as entered.
                if (hasBodyText) {
                    Text(
                        text = bodyText,
                        color = DevEcoTheme.foreground,
                        fontSize = 14.sp,
                        modifier = Modifier.wrapContentWidth(),
                    )
                }
            }

            // Overlay: positioned below the bubble via offset, never affects layout
            if (item.createdAt > 0) {
                val timestampInteractionSource = remember { MutableInteractionSource() }
                val timestampHovered by timestampInteractionSource.collectIsHoveredAsState()
                // Debounce hover: 300ms delay before showing full timestamp so quick
                // mouse passes don't flicker; exit is immediate.
                var timestampDebounced by remember { mutableStateOf(false) }
                LaunchedEffect(timestampHovered) {
                    if (timestampHovered) {
                        delay(300L)
                        timestampDebounced = true
                    } else {
                        timestampDebounced = false
                    }
                }
                val copyInteractionSource = remember { MutableInteractionSource() }
                val copyHovered by copyInteractionSource.collectIsHoveredAsState()
                val copyFocused by copyInteractionSource.collectIsFocusedAsState()
                val editInteractionSource = remember { MutableInteractionSource() }
                val editHovered by editInteractionSource.collectIsHoveredAsState()
                val editFocused by editInteractionSource.collectIsFocusedAsState()

                // Debounced visibility: show immediately when any action is hovered,
                // hide after 500ms delay only when all of them are unhovered
                var overlayVisible by remember { mutableStateOf(false) }
                LaunchedEffect(
                    isBubbleHovered,
                    timestampHovered,
                    copyHovered,
                    copyFocused,
                    editHovered,
                    editFocused,
                ) {
                    if (isBubbleHovered || timestampHovered || copyHovered || copyFocused || editHovered || editFocused) {
                        overlayVisible = true
                    } else {
                        delay(500L)
                        overlayVisible = false
                    }
                }

                // The overlay hangs below the bubble, outside this list item's bounds;
                // LazyColumn draws later items on top of it, so ask the list to lift
                // this item while the overlay shows or the next message covers it.
                LaunchedEffect(overlayVisible) { onOverlayLift?.invoke(overlayVisible) }
                DisposableEffect(Unit) { onDispose { onOverlayLift?.invoke(false) } }

                // Keyed on tick so the relative time re-formats every minute; reading
                // tick here (not as a bare statement) registers the snapshot read.
                val now = remember(tick) { System.currentTimeMillis() }

                val overlayAlpha by animateFloatAsState(
                    targetValue = if (overlayVisible) 1f else 0f,
                    animationSpec = tween(durationMillis = 150),
                    label = "overlayAlpha",
                )

                Row(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(y = DevEcoTheme.actionButtonSize.dp + 2.dp)
                        .alpha(overlayAlpha),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // On hover, the relative time crossfades in place into the full
                    // timestamp. IntrinsicSize.Max reserves the wider of the two so
                    // the Row layout never shifts when the displayed text changes.
                    val hoverAlpha by animateFloatAsState(
                        targetValue = if (timestampDebounced) 1f else 0f,
                        animationSpec = tween(durationMillis = 150),
                        label = "timestampHoverAlpha",
                    )
                    // CenterEnd: anchor both texts' right edge to the Box's right
                    // edge so "15:18" sits flush against the Spacer+copy button —
                    // same position as before the Box was widened for the crossfade.
                    Box(
                        modifier = Modifier
                            .width(IntrinsicSize.Max)
                            .height(DevEcoTheme.actionButtonSize.dp)
                            .hoverable(timestampInteractionSource),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Text(
                            text = MessageTimeFormatter.format(item.createdAt, now),
                            color = DevEcoTheme.muted,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .fillMaxHeight()
                                .wrapContentHeight(Alignment.CenterVertically)
                                .alpha(1f - hoverAlpha),
                        )
                        Text(
                            text = MessageTimeFormatter.formatHover(item.createdAt),
                            color = DevEcoTheme.muted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .fillMaxHeight()
                                .wrapContentHeight(Alignment.CenterVertically)
                                .alpha(hoverAlpha),
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Box(modifier = Modifier.hoverable(copyInteractionSource)) {
                        ActionButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(item.displayText))
                                copied = true
                            },
                            tint = DevEcoTheme.messageActionIcon,
                            hoverTint = DevEcoTheme.messageActionIcon,
                            hoverBackground = DevEcoTheme.copyActionHoverBackground,
                            tooltipText = if (overlayVisible) MyMessageBundle.message("message.tooltip.copy") else null,
                            contentDescription = MyMessageBundle.message("message.tooltip.copy"),
                            interactionSource = copyInteractionSource,
                        ) { color ->
                            if (copied) {
                                Icon(
                                    key = CheckmarkIconKey,
                                    contentDescription = null,
                                    tint = DevEcoTheme.green,
                                    modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
                                )
                            } else {
                                Icon(
                                    key = DevEcoIcons.iconKey("copy"),
                                    contentDescription = null,
                                    tint = color,
                                    modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
                                )
                            }
                        }
                    }
                    if (controller != null) {
                        Spacer(Modifier.width(2.dp))
                        Box(modifier = Modifier.hoverable(editInteractionSource)) {
                            val editBlockedReason = controller.editPromptBlockedReason(item)
                            ActionButton(
                                onClick = { controller.beginEditPrompt(item) },
                                tint = DevEcoTheme.messageActionIcon,
                                hoverTint = DevEcoTheme.messageActionIcon,
                                hoverBackground = DevEcoTheme.copyActionHoverBackground,
                                enabled = editBlockedReason == null,
                                tooltipText = if (overlayVisible) MyMessageBundle.message("message.tooltip.edit") else null,
                                disabledTooltipText = editBlockedReason?.let { MyMessageBundle.message(it) },
                                contentDescription = MyMessageBundle.message("message.tooltip.edit"),
                                interactionSource = editInteractionSource,
                            ) { color ->
                                Icon(
                                    key = DevEcoIcons.iconKey("edit"),
                                    contentDescription = null,
                                    tint = color,
                                    modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_INDICATOR_MS)
            copied = false
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalTextApi::class)
@Composable
private fun InlineUserMessageEditor(
    item: ConversationItem.User,
    edit: EditingPrompt,
    controller: SessionController,
) {
    val focusRequester = remember { FocusRequester() }
    val fieldState = remember(edit.sourceLocalId, controller.editRevision) {
        TextFieldState(edit.text)
    }
    val scrollState = rememberScrollState()

    LaunchedEffect(fieldState) {
        fieldState.edit { selection = TextRange(fieldState.text.length) }
        runCatching { focusRequester.requestFocus() }
    }

    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { controller.updateEditPromptText(it) }
    }

    LaunchedEffect(controller.editSubmitting) {
        if (!controller.editSubmitting) runCatching { focusRequester.requestFocus() }
    }

    fun submit() {
        if (!controller.canSubmitEditPrompt()) return
        val text = fieldState.text.toString().trim()
        if (text.isEmpty() && edit.attachments.isEmpty() && edit.fileReferences.isEmpty()) return
        controller.submitEditedPrompt(resolveMentions(controller.project, text))
    }

    val hasContent = fieldState.text.isNotBlank() || edit.attachments.isNotEmpty() || edit.fileReferences.isNotEmpty()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = USER_EDITOR_MAX_WIDTH_DP.dp)
                .fillMaxWidth()
                .clip(UserBubbleShape)
                .background(DevEcoTheme.userBubbleBg)
                .border(
                    1.dp,
                    DevEcoTheme.linkAccent.copy(alpha = 0.55f),
                    UserBubbleShape,
                )
                .padding(
                    horizontal = DevEcoTheme.userBubblePaddingH.dp,
                    vertical = DevEcoTheme.userBubblePaddingV.dp,
                ),
        ) {
            if (edit.attachments.isNotEmpty()) {
                UserAttachmentChips(edit.attachments, controller)
                if (edit.fileReferences.isNotEmpty() || fieldState.text.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                }
            }
            if (edit.fileReferences.isNotEmpty()) {
                FileReferenceChipRow(
                    fileRefs = edit.fileReferences,
                    onRemove = { /* Attachments are sent as captured when editing began. */ },
                    onClick = { fileRef ->
                        val line = if (fileRef.hasLineRange) fileRef.startLine - 1 else 0
                        controller.openFileAtLine(fileRef.path, line)
                    },
                    modifier = Modifier.padding(bottom = 6.dp),
                    showRemove = false,
                )
            }
            BasicTextField(
                state = fieldState,
                enabled = !controller.editSubmitting,
                textStyle = TextStyle(
                    color = DevEcoTheme.foreground,
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                ),
                cursorBrush = SolidColor(DevEcoTheme.linkAccent),
                scrollState = scrollState,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = USER_EDITOR_MIN_HEIGHT_DP.dp, max = USER_EDITOR_MAX_HEIGHT_DP.dp)
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown || controller.editSubmitting) {
                            return@onPreviewKeyEvent false
                        }
                        when {
                            event.key == Key.Escape -> {
                                controller.cancelEditPrompt()
                                true
                            }
                            (event.key == Key.Enter || event.key == Key.NumPadEnter) && event.isShiftPressed -> {
                                val selection = fieldState.selection
                                fieldState.edit {
                                    replace(selection.min, selection.max, "\n")
                                    this.selection = TextRange(selection.min + 1)
                                }
                                true
                            }
                            (event.key == Key.Enter || event.key == Key.NumPadEnter) &&
                                fieldState.composition == null &&
                                !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed -> {
                                submit()
                                true
                            }
                            else -> false
                        }
                    },
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (controller.editSubmitting) {
                    Text(
                        text = MyMessageBundle.message("session.edit.progress"),
                        color = DevEcoTheme.muted,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.weight(1f))
                InlineEditButton(
                    label = MyMessageBundle.message("session.edit.cancel"),
                    primary = false,
                    enabled = !controller.editSubmitting,
                ) {
                    controller.cancelEditPrompt()
                }
                Spacer(Modifier.width(8.dp))
                InlineEditButton(
                    label = MyMessageBundle.message("session.message.send"),
                    primary = true,
                    enabled = !controller.editSubmitting && controller.canSubmitEditPrompt() && hasContent,
                ) {
                    submit()
                }
            }
        }
    }
}

@Composable
private fun InlineEditButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val background = when {
        !enabled -> if (primary) DevEcoTheme.linkAccent.copy(alpha = 0.25f) else Color.Transparent
        primary && hovered -> DevEcoTheme.pressedAccent
        primary -> DevEcoTheme.linkAccent
        hovered -> DevEcoTheme.copyActionHoverBackground
        else -> Color.Transparent
    }
    val foreground = when {
        !enabled -> DevEcoTheme.muted.copy(alpha = 0.5f)
        primary -> DevEcoTheme.onAccent
        hovered -> DevEcoTheme.linkAccent
        else -> DevEcoTheme.muted
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(background)
            .hoverable(interactionSource, enabled = enabled)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = foreground,
            fontSize = 12.sp,
            fontWeight = if (primary) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@Composable
private fun UserAttachmentChips(attachments: List<PromptPart>, controller: SessionController?) {
    val images = attachments.filterIsInstance<PromptPart.Image>()
    val files = attachments.filterNot { it is PromptPart.Image }
    val openMentionReference = LocalOpenMentionReference.current

    if (images.isNotEmpty()) {
        FlowRow(
            modifier = Modifier.padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            images.forEach { att ->
                UserImageThumbnail(att)
            }
        }
    }
    if (files.isNotEmpty()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            files.forEach { att ->
                val path = att.promptPath().orEmpty()
                val contextKind = (att as? PromptPart.Resource.Text)
                    ?.takeIf { it.isMentionContext() }
                    ?.mentionContextKind()
                val reference = (att as? PromptPart.Resource.Text)?.mentionReference()
                val onClick: (() -> Unit)? = when {
                    contextKind != null && contextKind.isNavigableReference -> ({
                        openMentionReference(contextKind, reference.orEmpty(), att.promptName().orEmpty())
                    })
                    controller != null && contextKind == null -> ({
                        controller.openFileAtLine(path, 0)
                    })
                    else -> null
                }
                Row(
                    modifier = Modifier
                        .height(26.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(DevEcoTheme.muted.copy(alpha = 0.12f))
                        .then(
                            if (onClick != null) {
                                Modifier
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = onClick,
                                    )
                                    .pointerHoverIcon(PointerIcon.Hand, overrideDescendants = true)
                            } else Modifier
                        )
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (contextKind != null) {
                        MentionKindIcon(contextKind, Modifier.size(14.dp))
                    } else {
                        FileIcon(filePath = path, modifier = Modifier.size(14.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = att.promptName().orEmpty(),
                        color = DevEcoTheme.mutedGray,
                        fontSize = 12.sp,
                        fontFamily = if (contextKind == null) {
                            androidx.compose.ui.text.font.FontFamily.Monospace
                        } else {
                            androidx.compose.ui.text.font.FontFamily.Default
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 180.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun UserImageThumbnail(att: PromptPart.Image) {
    val onPreviewImage = LocalImagePreview.current
    var imageBitmap by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(att.path, att.cachedBase64Content) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val decoded = imageSourceBytes(att)?.let { decodeToImageBitmap(it) }
            ApplicationManager.getApplication().invokeLater { imageBitmap = decoded }
        }
    }
    Box(
        modifier = Modifier.size(48.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(DevEcoTheme.popupBackground)
            .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(6.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                ApplicationManager.getApplication().executeOnPooledThread {
                    val bytes = imageSourceBytes(att) ?: return@executeOnPooledThread
                    ApplicationManager.getApplication().invokeLater { onPreviewImage(bytes) }
                }
            },
    ) {
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap!!,
                contentDescription = att.name,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)),
            )
        } else {
            Icon(
                key = AllIconsKeys.FileTypes.Image,
                contentDescription = null,
                modifier = Modifier.size(24.dp).align(Alignment.Center),
            )
        }
    }
}

private fun imageSourceBytes(att: PromptPart.Image): ByteArray? =
    att.cachedBase64Content?.let {
        runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull()
    } ?: runCatching { java.io.File(att.path.orEmpty()).readBytes() }.getOrNull()
