package org.deveco.code.session.ui.messages

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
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
import org.deveco.code.session.ui.composer.ComposerContent
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.findHitTap
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.model.SESSION_FIND_USER_BODY_RUN
import org.deveco.code.session.model.SESSION_FIND_USER_ATTACHMENT_RUN
import org.deveco.code.session.model.SESSION_FIND_USER_COMMAND_RUN
import org.deveco.code.session.model.SESSION_FIND_USER_FILE_RUN
import org.deveco.code.session.model.sessionFindIndexedRun
import org.deveco.code.session.ui.composer.ComposerSlashCommand
import org.deveco.code.session.ui.composer.FileReferenceChipRow
import org.deveco.code.session.ui.composer.ImageViewerPopup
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
import org.deveco.code.session.ui.selection.LocalConversationSelection
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionAtomBlock
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.userAttachKey
import org.deveco.code.session.ui.selection.userBodyKey
import org.deveco.code.session.ui.selection.userCommandKey
import org.deveco.code.session.ui.selection.userFileKey
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val CheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)
private const val USER_EDITOR_MAX_WIDTH_DP = 760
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
    val dragActive = LocalSelectionDragActive.current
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
            DisableSelection {
                InlineUserMessageEditor(edit = editing, controller = controller)
            }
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
                    UserAttachmentChips(item.id, item.attachments, controller)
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
                        findRunKeyPrefix = SESSION_FIND_USER_FILE_RUN,
                        blockKeyForIndex = { index -> userFileKey(item.id, index) },
                        modifier = Modifier.then(if (hasTextAfter) Modifier.padding(bottom = 6.dp) else Modifier),
                    )
                }
                // A leading slash command keeps the composer's chip so a sent skill or
                // subagent prompt still reads as a command, not raw "/name" text.
                if (command != null) {
                    SlashCommandChip(
                        ComposerSlashCommand(command.name, command.name, command.icon),
                        findRunKey = SESSION_FIND_USER_COMMAND_RUN,
                        blockKey = userCommandKey(item.id),
                    )
                    if (hasBodyText) Spacer(Modifier.height(6.dp))
                }
                // The task text stays plain: no markdown rendering, so typed line
                // breaks and log/path content show exactly as entered.
                if (hasBodyText) {
                    val hitLayout = rememberFindHitLayout()
                    Text(
                        text = findHighlightedText(bodyText, SESSION_FIND_USER_BODY_RUN),
                        color = DevEcoTheme.foreground,
                        fontSize = 14.sp,
                        onTextLayout = { hitLayout.value = it },
                        modifier = Modifier
                            .wrapContentWidth()
                            .selectionIdentityBlock(userBodyKey(item.id), hitLayout, bodyText)
                            .findHitTap(SESSION_FIND_USER_BODY_RUN, hitLayout)
                            .findHitReveal(SESSION_FIND_USER_BODY_RUN, hitLayout),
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
                LaunchedEffect(timestampHovered, dragActive) {
                    if (dragActive || !timestampHovered) {
                        timestampDebounced = false
                    } else {
                        delay(300L)
                        timestampDebounced = true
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
                    dragActive,
                ) {
                    if (dragActive) {
                        overlayVisible = false
                    } else if (isBubbleHovered || timestampHovered || copyHovered || copyFocused || editHovered || editFocused) {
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
                    targetValue = if (overlayVisible && !dragActive) 1f else 0f,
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
                        targetValue = if (!dragActive && timestampDebounced) 1f else 0f,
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
                            fontFamily = FontFamily.SansSerif,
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
                    if (controller != null && !controller.isSideChat) {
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

@Composable
private fun InlineUserMessageEditor(
    edit: EditingPrompt,
    controller: SessionController,
) {
    val focusRequester = remember { FocusRequester() }
    var viewerBytes by remember(edit.sourceLocalId) { mutableStateOf<ByteArray?>(null) }

    LaunchedEffect(edit.sourceLocalId) {
        runCatching { focusRequester.requestFocus() }
    }
    LaunchedEffect(controller.editSubmitting) {
        if (!controller.editSubmitting) runCatching { focusRequester.requestFocus() }
    }

    fun submit() {
        // The controller owns the refusal reason; it shows the blocker itself
        // so a rejected send never looks like a dead button.
        val typed = edit.draft.text.trim()
        edit.draft.text = resolveMentions(controller.project, typed)
        controller.submitEditedPrompt()
    }

    val hasContent = edit.draft.hasContent
    Row(
        modifier = Modifier.fillMaxWidth().selectionExclusion(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.Top,
    ) {
        ComposerContent(
            controller = controller,
            project = controller.project,
            background = DevEcoTheme.panel,
            muted = DevEcoTheme.muted,
            accent = DevEcoTheme.linkAccent,
            input = edit.draft.text,
            onInputChanged = { edit.draft.text = it },
            placeholder = MyMessageBundle.message("session.edit.placeholder"),
            enabled = !controller.editSubmitting,
            onSend = { submit() },
            onStop = {},
            sendEnabled = !controller.editSubmitting && hasContent,
            isResponding = false,
            onPreviewImage = { viewerBytes = it },
            onDraftChanged = {},
            onOpenUrl = {},
            focusRequester = focusRequester,
            showFooter = false,
            compact = true,
            draft = edit.draft,
            inputStateKey = edit.sourceLocalId,
            showToolbar = false,
            historyEnabled = false,
            editMode = true,
            footerContent = {
                Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    if (controller.editReconcilePending) {
                        Text(
                            text = MyMessageBundle.message("session.edit.keepFiles.hint"),
                            color = DevEcoTheme.muted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Spacer(Modifier.weight(1f))
                            InlineEditButton(
                                label = MyMessageBundle.message("session.edit.retryQuery"),
                                primary = false,
                                enabled = !controller.editSubmitting,
                            ) {
                                controller.retryEditReconcile()
                            }
                            Spacer(Modifier.width(8.dp))
                            InlineEditButton(
                                label = MyMessageBundle.message("session.edit.keepFiles"),
                                primary = false,
                                enabled = !controller.editSubmitting && controller.canKeepFilesAndAbandonEdit,
                            ) {
                                controller.keepFilesAndAbandonEdit()
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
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
                            label = MyMessageBundle.message("session.edit.resend"),
                            primary = true,
                            // A refused send must stay clickable so the
                            // controller can explain the current blocker.
                            enabled = !controller.editSubmitting && hasContent,
                        ) {
                            submit()
                        }
                    }
                }
            },
            modifier = Modifier
                .widthIn(max = USER_EDITOR_MAX_WIDTH_DP.dp)
                .clip(UserBubbleShape),
        )
    }

    viewerBytes?.let { bytes ->
        ImageViewerPopup(imageBytes = bytes, onDismiss = { viewerBytes = null })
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
                role = androidx.compose.ui.semantics.Role.Button,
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
private fun UserAttachmentChips(itemId: String, attachments: List<PromptPart>, controller: SessionController?) {
    val images = attachments.withIndex().filter { it.value is PromptPart.Image }
    val files = attachments.withIndex().filterNot { it.value is PromptPart.Image }
    val openMentionReference = LocalOpenMentionReference.current

    if (images.isNotEmpty()) {
        FlowRow(
            modifier = Modifier.padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            images.forEach { indexed ->
                UserImageThumbnail(indexed.value as PromptPart.Image, userAttachKey(itemId, indexed.index))
            }
        }
    }
    if (files.isNotEmpty()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            files.forEachIndexed { index, indexed ->
                val att = indexed.value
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
                        .selectionAtomBlock(userAttachKey(itemId, indexed.index))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (contextKind != null) {
                        MentionKindIcon(contextKind, Modifier.size(14.dp))
                    } else {
                        FileIcon(filePath = path, modifier = Modifier.size(14.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    val runKey = sessionFindIndexedRun(SESSION_FIND_USER_ATTACHMENT_RUN, index)
                    Text(
                        text = findHighlightedText(att.promptName().orEmpty(), runKey),
                        color = DevEcoTheme.mutedGray,
                        fontSize = 12.sp,
                        fontFamily = if (contextKind == null) {
                            androidx.compose.ui.text.font.FontFamily.Monospace
                        } else {
                            androidx.compose.ui.text.font.FontFamily.Default
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 180.dp)
                            .findHitReveal(runKey),
                    )
                }
            }
        }
    }
}

@Composable
private fun UserImageThumbnail(att: PromptPart.Image, blockKey: String?) {
    val controller = LocalConversationSelection.current
    val onPreviewImage = LocalImagePreview.current
    var imageBitmap by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(controller, blockKey, att.name) {
        if (controller != null && blockKey != null) controller.updateImageText(blockKey, att.name)
    }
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
            }
            .selectionAtomBlock(blockKey),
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
