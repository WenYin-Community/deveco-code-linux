package org.deveco.code.session.ui.composer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentclientprotocol.annotations.UnstableApi
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.acp.AcpClientService
import org.deveco.code.platform.LocalComposePanel
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.session.SessionController
import org.deveco.code.session.media.SendImageOptimizer
import org.deveco.code.session.media.Thumbnailer
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.command.EDIT_DISABLED_SLASH_COMMANDS
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.model.configuration.ModelCapabilities
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.promptPath
import org.deveco.code.session.model.prompt.toFileReferences
import org.deveco.code.DevEcoIcons
import org.deveco.code.session.ui.messages.StopIconKey
import org.deveco.code.session.ui.selection.SelectionContainerKind
import org.deveco.code.session.ui.selection.selectionScrollPort
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.event.KeyEvent
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

private val log = Logger.getInstance("ComposerContent")

internal const val MAX_EXTERNAL_RESOURCE_BYTES = 16 * 1024

private const val OPENCODE_TERMS_URL = "https://legal.cloud.huawei.com/terms/scope/huawei/deveco-code/terms.htm?code=CN&language=zh-CN&branchid=0&contenttag=default"
private const val OPENCODE_PRIVACY_URL = "https://legal.cloud.huawei.com/terms/scope/huawei/deveco-code/privacy-statement.htm?code=CN&language=zh-CN&branchid=0&contenttag=default"

// Registered by the companion DevEco plugin; absent in standalone IDEs, so the
// complain link is hidden when the action cannot be resolved.
private const val COMPLAIN_ACTION_ID = "deveco.code.complain"

@OptIn(ExperimentalTextApi::class, ExperimentalFoundationApi::class, UnstableApi::class)
@Composable
internal fun ComposerContent(
    controller: SessionController,
    project: Project,
    background: Color,
    muted: Color,
    accent: Color,
    input: String,
    onInputChanged: (String) -> Unit,
    placeholder: String,
    suggestionPreview: String? = null,
    enabled: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    sendEnabled: Boolean,
    isResponding: Boolean,
    onPreviewImage: (ByteArray) -> Unit,
    onDraftChanged: (String) -> Unit = {},
    onOpenUrl: (String) -> Unit,
    onOpenFind: (() -> Unit)? = null,
    focusRequester: FocusRequester = remember { FocusRequester() },
    showFooter: Boolean = true,
    compact: Boolean = false,
    dragOverHighlight: Boolean = false,
    draft: PromptDraft = controller.chatSession.draft,
    inputStateKey: Any = controller.sessionId,
    showToolbar: Boolean = true,
    historyEnabled: Boolean = true,
    editMode: Boolean = false,
    footerContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    selectedSlashCommand: ComposerSlashCommand? = null,
    onSlashCommandSelected: (ComposerSlashCommand) -> Unit = {},
    onClearSlashCommand: () -> Unit = {},
    topNotice: (@Composable () -> Unit)? = null,
) {
    val pendingPrompt = controller.chatSession.pendingPromptDraft.takeIf { draft === controller.chatSession.draft }
    val imageAttachmentsSupported = ModelCapabilities.supportsImages(controller.selectedModel)
    val acpService = remember(project) { project.getService(AcpClientService::class.java) }
    val attachmentChooserGate = remember(controller.sessionId) { AttachmentFileChooserGate() }
    DisposableEffect(controller.sessionId) {
        onDispose { attachmentChooserGate.dispose() }
    }
    fun composerActive() = !project.isDisposed && !controller.isDisposed && attachmentChooserGate.isActive
    val interactionSource = remember { MutableInteractionSource() }
    val textColor = DevEcoTheme.foreground
    val caretColor = JBColor.namedColor("TextField.caretForeground", 0xDFE1E5).toComposeColor()
    val borderColor = DevEcoTheme.popupBorder

    var slashDismissed by remember { mutableStateOf(false) }
    var slashIndex by remember { mutableStateOf(0) }
    var slashSectionKey by remember { mutableStateOf<String?>(null) }
    var pinnedSkillIds by remember(project) { mutableStateOf(pinnedSkills(project)) }
    var recentSlashEntries by remember(project) { mutableStateOf(recentSlashKeys(project)) }
    var historySlashEntries by remember(controller.sessionId) {
        mutableStateOf(controller.recentSlashCommandNames().map { "command:$it" })
    }

    var mentionDismissed by remember { mutableStateOf(false) }
    var mentionPickerOpen by remember { mutableStateOf(false) }
    var mentionIndex by remember { mutableStateOf(0) }
    var mentionCategory by remember { mutableStateOf(MentionCategory.RECENT) }
    var mentionFileItems by remember { mutableStateOf(emptyList<MentionItem>()) }
    var mentionRecentItems by remember { mutableStateOf(emptyList<MentionItem>()) }
    var mentionTaskItems by remember { mutableStateOf(emptyList<MentionItem>()) }
    var mentionWebItems by remember { mutableStateOf(emptyList<MentionItem>()) }
    var mentionTerminalItems by remember { mutableStateOf(emptyList<MentionItem>()) }
    var mentionSubagentItems by remember { mutableStateOf(emptyList<MentionItem>()) }

    // Bumped every time a popup stops showing. The popup's Swing window closes
    // asynchronously, so its dismiss callback can land after our own state already hid
    // it — sometimes after the user typed a fresh "/" — and an unguarded write would
    // suppress the next popup until the next edit. A callback carrying an older
    // generation belongs to a window we hid ourselves and is ignored.
    var slashPopupGeneration by remember { mutableStateOf(0) }
    var mentionPopupGeneration by remember { mutableStateOf(0) }

    var composerBounds by remember { mutableStateOf(IntRect.Zero) }
    var composerCardBounds by remember { mutableStateOf(Rect.Zero) }
    val composePanel = LocalComposePanel.current
    val density = LocalDensity.current.density

    // TUI invariant via Compose's state-based text field: the component owns the
    // text AND the caret. IME events land in its internal buffer with no controlled
    // round-trip (the path CMP-9380 / JBR-9928 corrupt on macOS Wubi under the
    // TextFieldValue overload), while every programmatic write goes through
    // setInputText, which places the selection at the end of the new text — exactly
    // like the TUI assigns cursorOffset after insertText.
    val fieldState = remember(inputStateKey) { TextFieldState(input) }
    var mirroredText by remember(inputStateKey) { mutableStateOf(input) }
    var lastProgrammatic by remember(inputStateKey) { mutableStateOf<String?>(null) }
    fun setInputText(new: String) {
        lastProgrammatic = new
        fieldState.edit {
            replace(0, length, new)
            selection = TextRange(new.length)
        }
    }
    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { t ->
            if (t == mirroredText) return@collect
            mirroredText = t
            onInputChanged(t)
            onDraftChanged(t)
            if (t != lastProgrammatic) {
                slashDismissed = false
                mentionDismissed = false
            }
        }
    }
    // Parent string is authoritative for programmatic writes that bypass
    // setInputText (send-clear, draft restore, future external writes); sync it
    // into the field buffer only on divergence so user-edit echoes from the
    // snapshotFlow above never reset the selection here.
    LaunchedEffect(input) {
        if (input != fieldState.text.toString()) setInputText(input)
    }

    // Cleanup: previously a synthetic End key was dispatched here to move the caret
    // after programmatic inserts. With state-based fields the selection is written
    // inside setInputText, so no synthetic key machinery remains.
    // Marks the synthetic bare-Enter dispatch below so onPreviewKeyEvent lets it
    // through to the text field (NEW_LINE) instead of treating it as a send.
    var pendingSyntheticNewline by remember { mutableStateOf(false) }
    // Identity for the AWT paste bridge: only the focused composer owns the
    // handler, so a Cmd+V in one tab never pastes into another session's draft.
    val pasteToken = remember { Any() }
    // Draft text captured when a modifier goes down. A file copied in Finder also
    // carries the file name as text, which the platform pastes before this
    // composer's image handler runs; the snapshot lets us drop that snippet.
    var pasteSnapshot by remember { mutableStateOf<String?>(null) }
    DisposableEffect(pasteToken) {
        onDispose { ComposerPasteHub.deactivate(pasteToken) }
    }
    // TUI parity (prompt/history.tsx move(): "if (current.input !== input &&
    // input.length) return"): history navigation is a no-op while a non-empty
    // draft that doesn't match the recalled entry occupies the field, so an
    // unsent draft can never be overwritten by recall — and the ↓-past-newest
    // clear only ever restores the empty state navigation started from.
    var recalledText by remember(inputStateKey) { mutableStateOf<String?>(null) }
    fun recallAllowed(input: String) = input.isEmpty() || input == recalledText

    // ChatGPT-style paste: files and images on the clipboard become attachments
    // instead of being dropped by the text field. Text pastes fall through to
    // the normal editor path.
    fun pasteAttachmentsFromClipboard(): Boolean {
        fun restorePastedText(snapshot: String?, pastedText: String?) {
            if (snapshot == null || pastedText == null) return
            val current = fieldState.text.toString()
            val inserted = when {
                current.startsWith(snapshot) -> current.substring(snapshot.length)
                current.endsWith(snapshot) -> current.substring(0, current.length - snapshot.length)
                else -> null
            }
            if (inserted == pastedText) setInputText(snapshot)
        }

        val files = ClipboardFiles.read()
        if (files.isNotEmpty()) {
            val snapshot = pasteSnapshot
            val pastedText = ClipboardImage.readText()
            ApplicationManager.getApplication().executeOnPooledThread {
                val vfiles = files.mapNotNull(::dropFileToVirtualFile)
                ApplicationManager.getApplication().invokeLater {
                    if (!composerActive()) return@invokeLater
                    if (vfiles.isNotEmpty()) addAttachmentFiles(controller, vfiles, ::composerActive)
                    restorePastedText(snapshot, pastedText)
                }
            }
            pasteSnapshot = null
            focusRequester.requestFocus()
            return true
        }

        val image = ClipboardImage.read() ?: return false
        val snapshot = pasteSnapshot
        val pastedText = ClipboardImage.readText()
        ApplicationManager.getApplication().executeOnPooledThread {
            val png = ClipboardImage.toPngBytes(image) ?: return@executeOnPooledThread
            val saved = runCatching { ClipboardImage.save(png) }
                .onFailure { log.warn("Failed to save pasted image", it) }
                .getOrNull() ?: return@executeOnPooledThread
            val thumbnail = runCatching { Thumbnailer.generateThumbnail(png) }
                .onFailure { log.warn("Failed to generate pasted image thumbnail", it) }
                .getOrNull()
            val optimized = runCatching { SendImageOptimizer.optimize(png, "image/png") }
                .onFailure { log.warn("Failed to optimize pasted image", it) }
                .getOrNull()
            val optimizedMime = optimized?.let { if (it.size < png.size) "image/jpeg" else "image/png" }
            ApplicationManager.getApplication().invokeLater {
                val attached = draft.attachments.any {
                    it is org.deveco.code.session.model.prompt.PromptPart.Image && it.path == saved.path
                }
                if (!attached) {
                    val image = draft.addImageAttachment(
                        path = saved.path,
                        name = MyMessageBundle.message("composer.pastedImage"),
                        mimeType = "image/png",
                    )
                    thumbnail?.let { draft.updateImageThumbnail(saved.path, it) }
                    if (optimized != null && optimizedMime != null) {
                        ApplicationManager.getApplication().executeOnPooledThread {
                            runCatching { image.prepareBase64Content(optimized, optimizedMime) }
                                .onFailure { log.warn("Failed to prepare pasted image", it) }
                        }
                    }
                }
                restorePastedText(snapshot, pastedText)
            }
        }
        pasteSnapshot = null
        focusRequester.requestFocus()
        return true
    }

    val slashItems = remember(input, slashDismissed, controller.models, controller.commands, editMode) {
        if (slashDismissed) emptyList()
        else computeSlashItems(input, controller.models, controller.commands).filterNot { item ->
            editMode && item.kind == SlashItemKind.COMMAND && item.payload in EDIT_DISABLED_SLASH_COMMANDS
        }
    }

    // Refresh skill commands from HTTP API when user first types /
    var slashTriggered by remember { mutableStateOf(false) }
    LaunchedEffect(input.startsWith("/")) {
        val startsWithSlash = input.startsWith("/")
        // Leaving the slash context clears popup suppression and the selection so the
        // next "/" always starts fresh, even if a dismiss raced a programmatic change.
        if (!startsWithSlash) {
            slashDismissed = false
            slashIndex = 0
            slashSectionKey = null
        } else {
            recentSlashEntries = recentSlashKeys(project)
            historySlashEntries = controller.recentSlashCommandNames().map { "command:$it" }
        }
        val isSlash = startsWithSlash && !slashDismissed
        if (isSlash && !slashTriggered) controller.refreshCommands()
        slashTriggered = isSlash
    }
    val slashVisible = slashItems.isNotEmpty() && !mentionPickerOpen
    val recentSlashLookup = remember(recentSlashEntries, historySlashEntries) {
        (recentSlashEntries + historySlashEntries)
            .distinct()
            .take(RECENT_SLASH_ITEMS_LIMIT)
    }
    val slashGroups = remember(slashItems, pinnedSkillIds, recentSlashLookup) {
        slashSections(slashItems, pinnedSkillIds, recentSlashLookup)
    }
    val activeSlashSection = slashGroups.firstOrNull { it.labelKey == slashSectionKey }
        ?: slashGroups.firstOrNull { it.indices.isNotEmpty() }
        ?: slashGroups.firstOrNull()
    val effectiveSlashIndex = activeSlashSection?.let { section ->
        slashIndex.takeIf { it in section.indices } ?: section.indices.firstOrNull()
    } ?: 0

    LaunchedEffect(slashItems.size) {
        if (slashIndex > 0 && slashIndex > slashItems.lastIndex) {
            slashIndex = maxOf(0, slashItems.lastIndex)
        }
    }

    // The mention popup shares one catalog between the @ trigger and the + button.
    // The state-based text field exposes its caret, but completions conventionally
    // assume the cursor is at the end, so keep that behavior here.
    val mentionQuery = mentionQueryAt(fieldState.text.toString(), fieldState.selection.end)
    val mentionVisible = mentionPickerOpen || (mentionQuery != null && !mentionDismissed)
    val mentionCategories = remember { MentionCategory.entries }
    val externalMentionItems = LocalMentionExternalItems.current

    LaunchedEffect(mentionVisible, project, controller.sessionId) {
        if (!mentionVisible) return@LaunchedEffect
        val sessions = withContext(Dispatchers.IO) {
            runCatching { acpService.listSessions() }.getOrDefault(emptyList())
        }
        mentionTaskItems = chatSessionMentionItems(sessions, controller.sessionId)
    }

    LaunchedEffect(mentionVisible, mentionQuery?.text, project) {
        if (!mentionVisible) {
            mentionFileItems = emptyList()
            mentionRecentItems = emptyList()
            mentionTaskItems = emptyList()
            mentionWebItems = emptyList()
            mentionTerminalItems = emptyList()
            mentionSubagentItems = emptyList()
            return@LaunchedEffect
        }
        delay(60)
        val query = mentionQuery?.text.orEmpty()
        val external = externalMentionItems()
        val result = withContext(Dispatchers.Default) {
            ReadAction.compute<Pair<List<MentionItem>, List<MentionItem>>, RuntimeException> {
                searchProjectFiles(query, project) to recentFileMentionItems(project)
            }
        }
        mentionFileItems = result.first
        mentionRecentItems = result.second
        mentionWebItems = external.web
        mentionTerminalItems = external.terminals
        mentionSubagentItems = subagentMentionItems(controller)
    }

    val mentionCatalog = remember(
        mentionQuery?.text,
        mentionFileItems,
        mentionRecentItems,
        mentionTaskItems,
        mentionWebItems,
        mentionTerminalItems,
        mentionSubagentItems,
    ) {
        buildMentionCatalog(
            query = mentionQuery?.text.orEmpty(),
            recent = mentionRecentItems,
            files = mentionFileItems,
            tasks = mentionTaskItems,
            web = mentionWebItems,
            terminals = mentionTerminalItems,
            subagents = mentionSubagentItems,
        )
    }
    val mentionItems = mentionCatalog[mentionCategory]
    val effectiveMentionIndex = if (mentionIndex in mentionItems.indices) mentionIndex else -1

    LaunchedEffect(mentionItems.size) {
        if (mentionItems.isNotEmpty() && mentionIndex > mentionItems.lastIndex) {
            mentionIndex = mentionItems.lastIndex
        }
    }

    LaunchedEffect(mentionVisible) {
        if (!mentionVisible) {
            mentionPickerOpen = false
            mentionPopupGeneration++
        } else if (!mentionPickerOpen) {
            mentionCategory = MentionCategory.RECENT
            mentionIndex = 0
        }
    }

    LaunchedEffect(mentionQuery?.text) {
        if (mentionQuery != null) mentionIndex = 0
    }

    LaunchedEffect(slashVisible) { if (!slashVisible) slashPopupGeneration++ }

    fun selectSlashItem(item: SlashItem): Boolean {
        // Guarded: an unattached FocusRequester throws, and an exception escaping this
        // handler aborts the key dispatch with the popup state half-applied.
        runCatching { focusRequester.requestFocus() }
        recentSlashEntries = recordRecentSlashItem(project, item)
        when (item.kind) {
            SlashItemKind.COMMAND -> {
                when (item.payload) {
                    // Lifecycle/context ops act on the session itself and take no
                    // arguments: run on selection. Prompt-style server commands insert
                    // instead so the user can add arguments before sending.
                    "compact" -> {
                        if (controller.ready && controller.sendPrompt("/compact")) {
                            setInputText("")
                        }
                    }
                    "new" -> {
                        setInputText("")
                        DevEcoSessionActions.forProject(project).newSession()
                    }
                    "models" -> {
                        setInputText("/models ")
                        slashDismissed = false
                    }
                }
            }
            SlashItemKind.MODEL -> {
                item.payload?.let { controller.selectModel(it) }
                setInputText("")
            }
            SlashItemKind.SERVER_COMMAND -> {
                item.toComposerSlashCommand()?.let { command ->
                    // Keep the command out of the text field so it renders as a
                    // compact chip. Sending re-attaches "/name" ahead of the args,
                    // and a bare agent command stays unsendable until it has a task.
                    onSlashCommandSelected(command)
                    setInputText("")
                    slashDismissed = true
                }
            }
        }
        return true
    }

    fun requestFileChooser(imagesOnly: Boolean) {
        requestAttachmentFileChooser(
            project = project,
            imagesOnly = imagesOnly,
            focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner,
            gate = attachmentChooserGate,
            isOwnerActive = ::composerActive,
        ) { files ->
            if (!composerActive()) return@requestAttachmentFileChooser
            addAttachmentFiles(controller, files.toList(), ::composerActive)
            runCatching { focusRequester.requestFocus() }
        }
    }

    fun selectMentionItem(item: MentionItem): Boolean {
        val text = fieldState.text.toString()
        val mention = mentionQueryAt(text, fieldState.selection.end)
        if (mention != null) setInputText(text.substring(0, mention.start))
        mentionPickerOpen = false
        mentionDismissed = true

        if (item.kind == MentionKind.PICK) {
            requestFileChooser(false)
            return true
        }

        if (draft.fileReferences.any { it.path == item.path } ||
            draft.attachments.any { it.promptPath() == item.path }
        ) {
            runCatching { focusRequester.requestFocus() }
            return true
        }

        mentionContextPart(item)?.let { part ->
            draft.addContextPart(part)
            runCatching { focusRequester.requestFocus() }
            return true
        }

        val action = mentionAttachmentAction(item.name, controller.selectedModel)
        if (action == MentionAttachmentAction.REJECT_IMAGE) {
            if (!project.isDisposed) {
                com.intellij.openapi.ui.Messages.showWarningDialog(
                    project,
                    MyMessageBundle.message("composer.attachment.image.unsupported"),
                    MyMessageBundle.message("composer.attachment.image"),
                )
            }
            runCatching { focusRequester.requestFocus() }
            return true
        }
        when (action) {
            MentionAttachmentAction.IMAGE ->
                addImageAttachment(draft, project, item.path, item.name, detectMimeType(item.name), ::composerActive)
            MentionAttachmentAction.FILE_REFERENCE ->
                draft.addFileReference(FileReference(path = item.path, startLine = 0, endLine = 0))
            MentionAttachmentAction.REJECT_IMAGE -> Unit
        }
        runCatching { focusRequester.requestFocus() }
        return true
    }

    Column(modifier.fillMaxWidth().padding(
        start = if (compact) 0.dp else 24.dp,
        end = if (compact) 0.dp else 24.dp,
        bottom = if (compact) 0.dp else 6.dp,
    )) {
        topNotice?.invoke()
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                // Same surface token as the session-list sidebar so both themes match.
                .background(DevEcoTheme.panel)
                .composerDropHighlight(highlight = DevEcoTheme.accent, active = enabled && dragOverHighlight)
                .onGloballyPositioned { composerCardBounds = it.boundsInWindow() }
                .padding(start = 10.dp, top = 2.dp, end = 14.dp, bottom = 8.dp),
        ) {
            val attachments = draft.attachments
            val fileRefs = draft.fileReferences
            val composerScrollState = rememberScrollState()
            // ScrollState reports maxValue = Int.MAX_VALUE until its first measure.
            // Showing the fillMaxHeight() scrollbar in that frame stretches the
            // bounded input Box to 200dp before collapsing back to its 88dp default.
            val composerOverflow by remember {
                derivedStateOf {
                    composerScrollState.viewportSize > 0 && composerScrollState.maxValue > 0
                }
            }
            val scrollbarAlpha by animateFloatAsState(if (composerOverflow) 1f else 0f)
            // Chips and text share one fixed-height scrollable zone, so adding
            // attachments never grows the card; the caret is followed into view
            // manually because the field's own scroller stays idle here.
            var composerLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
            // Top of the text field in scroll-content pixels: the cursor rect from
            // onTextLayout is field-local, while the scroller spans attachments and
            // chips above the field, so caret following needs this offset.
            var fieldTopInContent by remember { mutableStateOf(0f) }
            LaunchedEffect(fieldState.selection, composerLayout, fieldTopInContent) {
                val layout = composerLayout ?: return@LaunchedEffect
                val state = composerScrollState
                if (state.maxValue == 0) return@LaunchedEffect
                val cursor = layout.getCursorRect(fieldState.selection.end)
                val top = fieldTopInContent + cursor.top
                val bottom = fieldTopInContent + cursor.bottom
                val viewport = state.viewportSize.toFloat()
                val target = when {
                    bottom > state.value + viewport -> bottom - viewport
                    top < state.value -> top
                    else -> return@LaunchedEffect
                }.toInt().coerceIn(0, state.maxValue)
                state.scrollTo(target)
            }
            val fieldTextStyle = TextStyle(color = if (!enabled) muted else textColor, fontSize = 15.sp, lineHeight = 22.sp)
            val fieldModifier = Modifier
                .focusRequester(focusRequester)
                .onFocusChanged { focus ->
                    if (focus.isFocused) {
                        ComposerPasteHub.activate(pasteToken) { pasteAttachmentsFromClipboard() }
                    } else {
                        ComposerPasteHub.deactivate(pasteToken)
                    }
                }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    // The composer owns focus after the find bar closes, but it
                    // lives outside the conversation's key handler; reopen the
                    // find bar here so Ctrl+F keeps working.
                    if (event.key == Key.F && (event.isCtrlPressed || event.isMetaPressed) && onOpenFind != null) {
                        onOpenFind.invoke()
                        return@onPreviewKeyEvent true
                    }
                    // Our own synthetic bare Enter (dispatched below to turn Shift+Enter
                    // into a newline): bypass every branch — including the mention/slash
                    // popup Enter handlers — so it reaches the text field and the desktop
                    // key mapping turns it into NEW_LINE at the real caret.
                    if (pendingSyntheticNewline) {
                        pendingSyntheticNewline = false
                        return@onPreviewKeyEvent false
                    }
                    if (event.key == Key.MetaLeft || event.key == Key.MetaRight ||
                        event.key == Key.CtrlLeft || event.key == Key.CtrlRight
                    ) {
                        pasteSnapshot = fieldState.text.toString()
                    }
                    val plainPaste = (
                        event.key == Key.V &&
                            (event.isMetaPressed || event.isCtrlPressed) &&
                            !event.isShiftPressed && !event.isAltPressed
                        ) ||
                        (
                            event.key == Key.Insert && event.isShiftPressed &&
                                !event.isMetaPressed && !event.isCtrlPressed && !event.isAltPressed
                            )
                    if (plainPaste && pasteAttachmentsFromClipboard()) {
                        return@onPreviewKeyEvent true
                    }
                    if (selectedSlashCommand != null &&
                        fieldState.text.isEmpty() &&
                        (event.key == Key.Backspace || event.key == Key.Delete)
                    ) {
                        onClearSlashCommand()
                        return@onPreviewKeyEvent true
                    }
                    // Recalled slash/mention text must not reopen its completion
                    // popup: while a popup is visible Up/Down navigate the popup
                    // instead of the history, freezing recall at the first slash
                    // entry. Suppress until the next real keystroke resets the
                    // flags in the snapshotFlow above.
                    fun applyRecalledPrompt(prompt: Prompt?) {
                        onClearSlashCommand()
                        val text = prompt?.text.orEmpty()
                        setInputText(text)
                        recalledText = text
                        draft.restore(prompt ?: Prompt(emptyList()))
                        slashDismissed = true
                        mentionDismissed = true
                        mentionPickerOpen = false
                    }
                    when {
                        mentionVisible && event.key == Key.DirectionUp -> {
                            if (mentionItems.isNotEmpty()) {
                                mentionIndex = if (mentionIndex !in mentionItems.indices) {
                                    mentionItems.lastIndex
                                } else {
                                    (mentionIndex - 1 + mentionItems.size) % mentionItems.size
                                }
                            }
                            true
                        }
                        mentionVisible && event.key == Key.DirectionDown -> {
                            if (mentionItems.isNotEmpty()) {
                                mentionIndex = if (mentionIndex !in mentionItems.indices) {
                                    0
                                } else {
                                    (mentionIndex + 1) % mentionItems.size
                                }
                            }
                            true
                        }
                        mentionVisible && (event.key == Key.DirectionLeft || event.key == Key.DirectionRight) -> {
                            val step = if (event.key == Key.DirectionRight) 1 else -1
                            val current = mentionCategories.indexOf(mentionCategory).coerceAtLeast(0)
                            mentionCategory = mentionCategories[(current + step + mentionCategories.size) % mentionCategories.size]
                            mentionIndex = 0
                            true
                        }
                        mentionVisible && event.key == Key.Escape -> {
                            mentionDismissed = true
                            mentionPickerOpen = false
                            true
                        }
                        mentionVisible && (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Tab) && !event.isShiftPressed -> {
                            if (effectiveMentionIndex in mentionItems.indices) {
                                selectMentionItem(mentionItems[effectiveMentionIndex])
                            }
                            true
                        }
                        slashVisible && (event.key == Key.DirectionLeft || event.key == Key.DirectionRight) -> {
                            if (slashGroups.isNotEmpty()) {
                                val step = if (event.key == Key.DirectionRight) 1 else -1
                                val current = slashGroups.indexOf(activeSlashSection).coerceAtLeast(0)
                                val next = slashGroups[(current + step + slashGroups.size) % slashGroups.size]
                                slashSectionKey = next.labelKey
                                slashIndex = next.indices.firstOrNull() ?: 0
                            }
                            true
                        }
                        slashVisible && event.key == Key.DirectionUp -> {
                            activeSlashSection?.indices?.takeIf { it.isNotEmpty() }?.let { indices ->
                                val current = indices.indexOf(effectiveSlashIndex).coerceAtLeast(0)
                                slashIndex = indices[(current - 1 + indices.size) % indices.size]
                            }
                            true
                        }
                        slashVisible && event.key == Key.DirectionDown -> {
                            activeSlashSection?.indices?.takeIf { it.isNotEmpty() }?.let { indices ->
                                val current = indices.indexOf(effectiveSlashIndex).coerceAtLeast(0)
                                slashIndex = indices[(current + 1) % indices.size]
                            }
                            true
                        }
                        slashVisible && event.key == Key.Escape -> {
                            slashDismissed = true
                            true
                        }
                        slashVisible && (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Tab) && !event.isShiftPressed -> {
                            if (effectiveSlashIndex in slashItems.indices &&
                                activeSlashSection?.indices?.contains(effectiveSlashIndex) == true
                            ) {
                                selectSlashItem(slashItems[effectiveSlashIndex])
                            } else {
                                false
                            }
                        }
                        historyEnabled && !mentionVisible && !slashVisible &&
                            event.key == Key.DirectionUp && !event.isShiftPressed -> {
                            // Multi-line input: let the caret move up through earlier lines;
                            // history recall only fires once the caret already sits on the
                            // first line (TUI parity: "if (cursorOffset !== 0) return false").
                            val textBeforeCaret = fieldState.text.toString()
                                .substring(0, fieldState.selection.min)
                            val caretAtFirstLine = '\n' !in textBeforeCaret
                            if (!caretAtFirstLine) return@onPreviewKeyEvent false
                            if (!recallAllowed(fieldState.text.toString())) return@onPreviewKeyEvent false
                            val prev = controller.navigateHistory(-1)
                            if (prev != null) {
                                applyRecalledPrompt(prev)
                                true
                            } else false
                        }
                        historyEnabled && !mentionVisible && !slashVisible &&
                            event.key == Key.DirectionDown && !event.isShiftPressed -> {
                            // Mirror of Up: caret moves down through later lines first; the
                            // next-history recall only fires from the last line.
                            val textAfterCaret = fieldState.text.toString()
                                .substring(fieldState.selection.max)
                            val caretAtLastLine = '\n' !in textAfterCaret
                            if (!caretAtLastLine) return@onPreviewKeyEvent false
                            if (!recallAllowed(fieldState.text.toString())) return@onPreviewKeyEvent false
                            val next = controller.navigateHistory(1)
                            applyRecalledPrompt(next)
                            true
                        }
                        event.key == Key.Enter || event.key == Key.NumPadEnter -> {
                            when {
                                // Shift+Enter / Shift+NumPadEnter inserts a newline. The
                                // platform key mapping only maps a *bare* Enter/NumPadEnter to
                                // NEW_LINE (Shift+Enter maps to null, and we'd otherwise send),
                                // so consume the shifted key and re-dispatch a modifier-free
                                // Enter KEY_PRESSED. The pendingSyntheticNewline guard at the
                                // top of this handler keeps that bare Enter from being
                                // interpreted as a send or as a popup selection.
                                event.isShiftPressed -> {
                                    // Capture the focus owner during the real key event (it is
                                    // the Compose host); re-resolving inside invokeLater could
                                    // hand the bare Enter to a different component if focus moved
                                    // in between. Compose key dispatch inside dispatchEvent is
                                    // synchronous, so the preview guard above has already
                                    // consumed the flag by the time it returns — the finally only
                                    // covers a dispatch that never reached the guard, since a
                                    // stale flag would swallow the user's next real Enter as a
                                    // newline instead of a send.
                                    val target = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                                    if (target != null) {
                                        pendingSyntheticNewline = true
                                        SwingUtilities.invokeLater {
                                            try {
                                                val timestamp = System.currentTimeMillis()
                                                target.dispatchEvent(KeyEvent(target, KeyEvent.KEY_PRESSED, timestamp, 0, KeyEvent.VK_ENTER, KeyEvent.CHAR_UNDEFINED))
                                                target.dispatchEvent(KeyEvent(target, KeyEvent.KEY_RELEASED, timestamp, 0, KeyEvent.VK_ENTER, KeyEvent.CHAR_UNDEFINED))
                                            } finally {
                                                pendingSyntheticNewline = false
                                            }
                                        }
                                    }
                                    true
                                }
                                else -> {
                                    onSend()
                                    true
                                }
                            }
                        }
                        else -> false
                    }
                }
            val fieldDecorator = object : TextFieldDecorator {
                @Composable
                override fun Decoration(innerTextField: @Composable () -> Unit) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 34.dp)) {
                        val hasContent = fieldState.text.isNotEmpty() ||
                            selectedSlashCommand != null ||
                            draft.attachments.isNotEmpty() ||
                            draft.fileReferences.isNotEmpty()
                        if (!hasContent) {
                            Text(
                                placeholder,
                                color = muted,
                                fontSize = 15.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                        // Hover preview from a suggestion capsule: an opaque layer
                        // covers the field (draft text, placeholder and caret), so the
                        // ghosted suggestion reads as replacing the input while the
                        // pointer stays over the capsule; the real draft is untouched.
                        // Paint the composer card's own surface token (panel), not the
                        // input-background token: themes that tint the two differently
                        // would otherwise show a mismatched block over the field.
                        val preview = suggestionPreview
                        if (preview != null) {
                            Box(Modifier.matchParentSize().background(DevEcoTheme.panel)) {
                                Text(
                                    preview,
                                    color = muted,
                                    fontSize = 15.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            // Input zone: 88dp by default (a single line plus two characters of
            // breathing room), grows with content up to 200dp and
            // scrolls beyond that; chips and text share this one scroll area, so
            // the card height stays bounded either way. The outer cap+clip is a
            // defensive second bound so no child measure pass can stretch the card.
            Box(Modifier.fillMaxWidth().heightIn(max = 200.dp).clipToBounds().selectionScrollPort(SelectionContainerKind.COMPOSER, composerScrollState)) {
                Column(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 88.dp, max = 200.dp)
                        // Top/start inset wraps the scroller: a fixed 12dp chrome
                        // gap that content scrolls beneath, never away.
                        .padding(start = 5.dp, top = 12.dp)
                        .verticalScroll(composerScrollState),
                ) {
                    ComposerAttachments(
                        attachments = attachments,
                        thumbnailFor = draft::attachmentThumbnail,
                        onRemove = { index -> draft.removeAttachmentAt(index) },
                        onPreview = onPreviewImage,
                        onOpenFile = { path -> controller.openFileAtLine(path, 0) },
                    )
                    if (fileRefs.isNotEmpty() || pendingPrompt != null) {
                        FileReferenceChipRow(
                            fileRefs = fileRefs,
                            onRemove = { fileRef -> draft.removeFileReference(fileRef) },
                            onClick = { fileRef ->
                                val line = if (fileRef.hasLineRange) fileRef.startLine - 1 else 0
                                controller.openFileAtLine(fileRef.path, line)
                            },
                        ) {
                            pendingPrompt?.let { pending ->
                                val preview = pending.text.lineSequence().firstOrNull()?.trim()?.take(20)
                                    ?: pending.text.take(20)
                                PendingPromptChip(
                                    preview = preview,
                                    onRemove = { controller.chatSession.clearPendingPromptDraft() },
                                )
                            }
                        }
                    }
                    if (attachments.isNotEmpty() || fileRefs.isNotEmpty() || pendingPrompt != null) {
                        Spacer(Modifier.height(4.dp))
                    }
                    selectedSlashCommand?.let { command ->
                        SlashCommandChip(command)
                        Spacer(Modifier.height(6.dp))
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .onGloballyPositioned { coords ->
                                // positionInParent is relative to the scrolled Column, whose
                                // origin now coincides with the scroll content origin (the
                                // 12dp top inset wraps the scroller, not the content).
                                fieldTopInContent = coords.positionInParent().y
                            },
                        verticalAlignment = Alignment.Top,
                    ) {
                        BasicTextField(
                            state = fieldState,
                            enabled = enabled,
                            textStyle = fieldTextStyle,
                            interactionSource = interactionSource,
                            cursorBrush = SolidColor(caretColor),
                            decorator = fieldDecorator,
                            onTextLayout = { layoutResult -> composerLayout = layoutResult() },
                            modifier = fieldModifier.weight(1f),
                        )
                    }
                }
                // Overlay only while the content is actually clipped: maxValue > 0
                // means chips + text exceed the fixed viewport height.
                if (composerOverflow || scrollbarAlpha > 0f) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(composerScrollState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(10.dp)
                            .padding(start = 2.dp, end = 2.dp, top = 14.dp, bottom = 2.dp).alpha(scrollbarAlpha),
                        style = ScrollbarStyle(
                            minimalHeight = 16.dp,
                            thickness = 6.dp,
                            shape = RoundedCornerShape(3.dp),
                            hoverDurationMillis = 300,
                            unhoverColor = DevEcoTheme.scrollbarThumb,
                            hoverColor = DevEcoTheme.scrollbarThumbHover,
                        ),
                    )
                }
                // Read at composition time: the dismiss callback compares the
                // generation of the show cycle it was attached to with the current one.
                val slashGeneration = slashPopupGeneration
                val mentionGeneration = mentionPopupGeneration
                ComposerPopups(
                    host = composePanel,
                    anchor = composerCardBounds,
                    density = density,
                    slashVisible = slashVisible,
                    slashItems = slashItems,
                    recentSlashKeys = recentSlashLookup,
                    activeSlashSectionLabel = activeSlashSection?.labelKey,
                    effectiveSlashIndex = effectiveSlashIndex,
                    pinnedSkills = pinnedSkillIds,
                    onTogglePin = { item ->
                        item.payload?.let { pinnedSkillIds = togglePinnedSkill(project, it) }
                    },
                    onSlashSelect = { selectSlashItem(it) },
                    onSlashSectionChange = { section ->
                        slashSectionKey = section.labelKey
                        slashIndex = section.indices.firstOrNull() ?: 0
                    },
                    onSlashHoverIndex = { slashIndex = it },
                    onSlashDismiss = {
                        if (slashGeneration == slashPopupGeneration) {
                            slashDismissed = true
                        }
                    },
                    background = background,
                    muted = muted,
                    accent = accent,
                    isolateSelection = editMode,
                )
                val mentionPopupContent: @Composable () -> Unit = {
                    val query = mentionQueryAt(fieldState.text.toString(), fieldState.selection.end)?.text.orEmpty()
                    val items = mentionCatalog[mentionCategory]
                    val popupBody: @Composable () -> Unit = {
                        MentionPopupContent(
                            catalog = mentionCatalog,
                            categories = mentionCategories,
                            category = mentionCategory,
                            query = query,
                            selectedIndex = if (mentionIndex in items.indices) mentionIndex else -1,
                            background = background,
                            muted = muted,
                            accent = accent,
                            onCategoryChange = {
                                mentionCategory = it
                                mentionIndex = 0
                            },
                            onSelect = { selectMentionItem(it) },
                            onHoverIndexChange = { mentionIndex = it },
                        )
                    }
                    // Same selection isolation as the slash popup in edit mode.
                    if (editMode) DisableSelection { popupBody() } else popupBody()
                }
                DisposableEffect(
                    mentionVisible,
                    composePanel,
                    composerCardBounds,
                    density,
                    background,
                    muted,
                    accent,
                ) {
                    if (!mentionVisible || composePanel == null || composerCardBounds.width <= 0f) {
                        return@DisposableEffect onDispose {}
                    }
                    val popup = showComposerPopup(
                        host = composePanel,
                        anchor = composerCardBounds,
                        density = density,
                        size = Dimension(
                            MENTION_POPUP_TOTAL_WIDTH.value.roundToInt(),
                            MENTION_POPUP_HEIGHT.value.roundToInt(),
                        ),
                        content = mentionPopupContent,
                        onDismiss = {
                            if (mentionGeneration == mentionPopupGeneration) {
                                mentionDismissed = true
                                mentionPickerOpen = false
                            }
                        },
                    )
                    onDispose { popup.cancel() }
                }
            }
            if (showToolbar) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                // Retina windows report roughly 600dp for the main composer.
                // These breakpoints only collapse once the panel approaches
                // docked-sidebar widths.
                val showModeLabel = maxWidth >= 390.dp
                val showPermissionLabel = maxWidth >= 420.dp
                val showModelText = maxWidth >= 330.dp
                val showModelProvider = showModelText && maxWidth >= 490.dp
                val showModelEffort = showModelText && maxWidth >= 450.dp
                val showSelectorChevron = maxWidth >= 260.dp
                val showTokenUsage = maxWidth >= 220.dp
                val showModelSelector = maxWidth >= 150.dp
                Row(
                    Modifier.fillMaxWidth().padding(top = 0.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f).clipToBounds(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AddAttachmentButton(
                            active = mentionPickerOpen,
                            onOpenMentionPicker = {
                                if (mentionPickerOpen) {
                                    mentionPickerOpen = false
                                    mentionDismissed = true
                                } else {
                                    mentionPickerOpen = true
                                    mentionDismissed = false
                                    mentionCategory = MentionCategory.FILE
                                    mentionIndex = -1
                                    focusRequester.requestFocus()
                                }
                            },
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.widthIn(min = if (showModeLabel) 86.dp else 0.dp)) {
                            ModeSelector(
                                controller = controller,
                                muted = muted,
                                inputFocusRequester = focusRequester,
                                showLabel = showModeLabel,
                                showChevron = showSelectorChevron,
                            )
                        }
                        PermissionSelector(
                            controller = controller,
                            muted = muted,
                            inputFocusRequester = focusRequester,
                            showLabel = showPermissionLabel,
                            showChevron = showSelectorChevron,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (showTokenUsage && controller.conversationThread.tokenUsage.effectiveTotalTokens > 0L) {
                            TokenUsageRing(
                                controller = controller,
                                muted = muted,
                                textColor = textColor,
                                caretColor = caretColor,
                                borderColor = borderColor,
                                composerBounds = composerBounds,
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        if (showModelSelector) {
                            ModelSelector(
                                controller = controller,
                                muted = muted,
                                project = project,
                                inputFocusRequester = focusRequester,
                                showText = showModelText,
                                showProvider = showModelProvider,
                                showEffort = showModelEffort,
                                showChevron = showSelectorChevron,
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        val sendInteractionSource = remember { MutableInteractionSource() }
                        val bgIconKey = DevEcoIcons.iconKey("button-icon")
                        val sendIconKey = DevEcoIcons.iconKey("send")
                        val sendDisabledIconKey = DevEcoIcons.iconKey("send-disabled")
                        Tooltip(
                            tooltip = {
                                Text(
                                    MyMessageBundle.message(
                                        if (isResponding) "session.message.stop" else "session.message.send",
                                    ),
                                    fontSize = 12.sp,
                                )
                            },
                        ) {
                            Box(
                                Modifier
                                    .clickable(
                                        interactionSource = sendInteractionSource,
                                        indication = null,
                                        enabled = if (isResponding) !controller.stopping else sendEnabled,
                                    ) {
                                        if (isResponding) {
                                            onStop()
                                        } else {
                                            onSend()
                                        }
                                    }
                                    .handCursor(enabled = if (isResponding) !controller.stopping else sendEnabled),
                                contentAlignment = Alignment.Center,
                            ) {
                                // While a stop is in flight the button shows the same grey
                                // send icon as the disabled idle state: an existing,
                                // unmistakable "not clickable" affordance.
                                val stoppingNow = isResponding && controller.stopping
                                Icon(
                                    key = bgIconKey,
                                    contentDescription = if (isResponding) MyMessageBundle.message("session.message.stop") else MyMessageBundle.message("session.message.send"),
                                    modifier = Modifier.size(32.dp),
                                )
                                when {
                                    stoppingNow -> Icon(
                                        key = sendDisabledIconKey,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = Color.Unspecified,
                                    )
                                    isResponding -> Icon(
                                        key = StopIconKey,
                                        contentDescription = null,
                                        modifier = Modifier.size(12.dp),
                                        tint = Color.Unspecified,
                                    )
                                    else -> Icon(
                                        key = if (sendEnabled) sendIconKey else sendDisabledIconKey,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = Color.Unspecified,
                                    )
                                }
                            }
                        }
                    }
                }
                }
            } else {
                footerContent?.invoke()
            }
        }

        if (showFooter) ComposerFooter(onOpenUrl)
    }
}

// The shared attachment pipeline behind the "+" chooser, the "@" mention list
// and the drag-and-drop entry: turns every picked, dropped or pasted file into
// a draft part — directories become path references, images get the thumbnail
// + prepare pipeline, but only when the model supports them (the same gate
// that disables the "+" image entry and rejects "@" image mentions, so a
// text-only model never receives an image part), external text files are
// inlined, everything else becomes a mention.
// The draft model lives on the chat session (PromptDraft), so entries that
// arrive outside the composable route through here too. isTargetActive is
// re-read when background reads complete: a composer that was switched away
// or disposed mid-read gets no dialog and no late draft edit.
internal fun addAttachmentFiles(
    controller: SessionController,
    files: List<VirtualFile>,
    isTargetActive: () -> Boolean,
) {
    val draft = controller.chatSession.draft
    val project = controller.project
    val imagesSupported = ModelCapabilities.supportsImages(controller.selectedModel)
    var imageRejected = false
    files.forEach { vfile ->
        val name = vfile.name
        val path = vfile.path
        if (vfile.isDirectory) {
            draft.addFileMention(path)
        } else if (isSupportedImageFile(name)) {
            if (!imagesSupported) {
                imageRejected = true
            } else {
                addImageAttachment(draft, project, path, name, detectMimeType(name), isTargetActive)
            }
        } else if (isSupportedTextFile(name) && isOutsideProject(project.basePath, path)) {
            addExternalFileAttachment(draft, project, path, name, detectMimeType(name), isTargetActive)
        } else {
            draft.addFileMention(path)
        }
    }
    // One warning per batch covers a multi-image drop on a text-only model.
    if (imageRejected && isTargetActive() && !project.isDisposed) {
        com.intellij.openapi.ui.Messages.showWarningDialog(
            project,
            MyMessageBundle.message("composer.attachment.image.unsupported"),
            MyMessageBundle.message("composer.attachment.image"),
        )
    }
}

// Shared image pipeline: registers the draft part immediately, then reads,
// thumbnails and pre-compresses on a pool thread. Preparing the base64 payload
// there — on the same background thread as the thumbnail — means sending just
// reads the cache; that removes the seconds-long decode/scale/encode window
// during which an immediate stop click was swallowed.
internal fun addImageAttachment(
    draft: PromptDraft,
    project: Project,
    path: String,
    name: String,
    mimeType: String,
    isTargetActive: () -> Boolean,
) {
    val image = draft.addImageAttachment(path, name, mimeType)
    ApplicationManager.getApplication().executeOnPooledThread {
        val bytes = runCatching { java.io.File(path).readBytes() }
            .onFailure { log.warn("Failed to read image attachment: $name, path=$path", it) }
            .getOrNull()
        val thumbnail = bytes?.let {
            runCatching { Thumbnailer.generateThumbnail(it) }
                .onFailure { error -> log.warn("Failed to generate thumbnail for $name", error) }
                .getOrNull()
        }
        val prepared = bytes?.let {
            runCatching { image.prepareBase64Content(it, mimeType) }
                .onFailure { error -> log.warn("Failed to prepare image attachment: $name", error) }
                .getOrNull()
        }
        ApplicationManager.getApplication().invokeLater {
            if (prepared == null) {
                // The rollback is session-state hygiene and runs regardless; the
                // dialog only when the composer that started the read still shows.
                val removed = draft.removeAttachmentByPath(path)
                if (removed && isTargetActive() && !project.isDisposed) {
                    com.intellij.openapi.ui.Messages.showErrorDialog(
                        project,
                        MyMessageBundle.message("composer.attachment.image.failed", name),
                        MyMessageBundle.message("composer.attachment.image.failed.title"),
                    )
                }
                return@invokeLater
            }
            thumbnail?.let { draft.updateImageThumbnail(path, it) }
        }
    }
}

// Shared external-text pipeline: read off the EDT and inline into the draft.
// A file that cannot be read fails loudly for both entries instead of
// silently degrading to a mention.
internal fun addExternalFileAttachment(
    draft: PromptDraft,
    project: Project,
    path: String,
    name: String,
    mimeType: String,
    isTargetActive: () -> Boolean,
) {
    ApplicationManager.getApplication().executeOnPooledThread {
        val content = runCatching { readExternalResourceText(path) }
            .onFailure { log.warn("Failed to read external attachment: $name, path=$path", it) }
            .getOrNull()
        ApplicationManager.getApplication().invokeLater {
            if (!isTargetActive()) return@invokeLater
            if (content == null) {
                if (!project.isDisposed) {
                    com.intellij.openapi.ui.Messages.showErrorDialog(
                        project,
                        MyMessageBundle.message("composer.attachment.file.failed", name),
                        MyMessageBundle.message("composer.attachment.file.failed.title"),
                    )
                }
                return@invokeLater
            }
            draft.addFileAttachment(path, name, mimeType, content)
        }
    }
}

@Composable
private fun ComposerPopups(
    host: ComposePanel?,
    anchor: Rect,
    density: Float,
    slashVisible: Boolean,
    slashItems: List<SlashItem>,
    recentSlashKeys: List<String>,
    activeSlashSectionLabel: String?,
    effectiveSlashIndex: Int,
    pinnedSkills: Set<String>,
    onTogglePin: (SlashItem) -> Unit,
    onSlashSelect: (SlashItem) -> Unit,
    onSlashSectionChange: (SlashSection) -> Unit,
    onSlashHoverIndex: (Int) -> Unit,
    onSlashDismiss: () -> Unit,
    background: Color,
    muted: Color,
    accent: Color,
    isolateSelection: Boolean,
) {
    val slashContent = rememberUpdatedState<@Composable () -> Unit>({
        val popupBody: @Composable () -> Unit = {
            SlashCommandPopupContent(
                items = slashItems,
                pinnedSkills = pinnedSkills,
                recentKeys = recentSlashKeys,
                activeSectionLabel = activeSlashSectionLabel,
                selectedIndex = effectiveSlashIndex,
                background = background,
                muted = muted,
                accent = accent,
                onSelect = onSlashSelect,
                onTogglePin = onTogglePin,
                onSectionChange = onSlashSectionChange,
                onHoverIndexChange = onSlashHoverIndex,
            )
        }
        // Edit mode's inline composer row is excluded from the custom conversation
        // selection; keep popup content out of Compose text selection too so popup
        // clicks cannot interfere with selection handling.
        if (isolateSelection) DisableSelection { popupBody() } else popupBody()
    })
    DisposableEffect(slashVisible, host, anchor, density, background, muted, accent) {
        if (!slashVisible || host == null || anchor.width <= 0f) {
            return@DisposableEffect onDispose {}
        }
        val popup = showComposerPopup(
            host = host,
            anchor = anchor,
            density = density,
            size = Dimension(
                SLASH_POPUP_TOTAL_WIDTH.value.roundToInt(),
                SLASH_POPUP_HEIGHT.value.roundToInt(),
            ),
            content = { slashContent.value() },
            onDismiss = onSlashDismiss,
        )
        onDispose { popup.cancel() }
    }
}

@Composable
private fun ComposerFooter(onOpenUrl: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 0.dp)) {
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                MyMessageBundle.message("composer.disclaimer"),
                color = DevEcoTheme.disclaimerFg,
                fontSize = 11.sp,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .width(1.dp)
                    .height(16.dp)
                    .background(DevEcoTheme.disclaimerFg.copy(alpha = 0.5f))
            )
            Spacer(Modifier.width(10.dp))
            val linkColor = DevEcoTheme.disclaimerFg
            val termsInteraction = remember { MutableInteractionSource() }
            val termsHovered by termsInteraction.collectIsHoveredAsState()
            Text(
                MyMessageBundle.message("composer.termsOfUse"),
                color = if (termsHovered) linkColor.copy(alpha = DevEcoTheme.mutedActionAlpha) else linkColor,
                fontSize = 11.sp,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .drawBehind {
                        val y = size.height - 1f
                        drawLine(linkColor, Offset(0f, y), Offset(size.width, y), 1f)
                    }
                    .hoverable(termsInteraction)
                    .clickable(interactionSource = termsInteraction, indication = null) {
                        onOpenUrl(OPENCODE_TERMS_URL)
                    }
                    .handCursor(),
            )
            Spacer(Modifier.width(10.dp))
            val privacyInteraction = remember { MutableInteractionSource() }
            val privacyHovered by privacyInteraction.collectIsHoveredAsState()
            Text(
                MyMessageBundle.message("composer.privacyPolicy"),
                color = if (privacyHovered) linkColor.copy(alpha = DevEcoTheme.mutedActionAlpha) else linkColor,
                fontSize = 11.sp,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .drawBehind {
                        val y = size.height - 1f
                        drawLine(linkColor, Offset(0f, y), Offset(size.width, y), 1f)
                    }
                    .hoverable(privacyInteraction)
                    .clickable(interactionSource = privacyInteraction, indication = null) {
                        onOpenUrl(OPENCODE_PRIVACY_URL)
                    }
                    .handCursor(),
            )
            val complainAction = remember { ActionManager.getInstance().getAction(COMPLAIN_ACTION_ID) }
            if (complainAction != null) {
                Spacer(Modifier.width(10.dp))
                Box(
                    Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(DevEcoTheme.disclaimerFg.copy(alpha = 0.5f))
                )
                Spacer(Modifier.width(10.dp))
                val complainInteraction = remember { MutableInteractionSource() }
                val complainHovered by complainInteraction.collectIsHoveredAsState()
                Text(
                    MyMessageBundle.message("composer.complain"),
                    color = if (complainHovered) linkColor.copy(alpha = DevEcoTheme.mutedActionAlpha) else linkColor,
                    fontSize = 11.sp,
                    softWrap = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .drawBehind {
                            val y = size.height - 1f
                            drawLine(linkColor, Offset(0f, y), Offset(size.width, y), 1f)
                        }
                        .hoverable(complainInteraction)
                        .clickable(interactionSource = complainInteraction, indication = null) {
                            ActionManager.getInstance().tryToExecute(
                                complainAction,
                                null,
                                KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner,
                                null,
                                true,
                            )
                        }
                        .handCursor(),
                )
            }
        }
    }
}

internal fun isOutsideProject(basePath: String?, path: String): Boolean {
    if (basePath.isNullOrBlank()) return true
    return runCatching {
        !Path.of(path).toAbsolutePath().normalize()
            .startsWith(Path.of(basePath).toAbsolutePath().normalize())
    }.getOrDefault(true)
}

internal fun readExternalResourceText(path: String): String {
    val bytes = ByteArray(MAX_EXTERNAL_RESOURCE_BYTES + 1)
    val count = FileInputStream(path).use { input ->
        var total = 0
        while (total < bytes.size) {
            val read = input.read(bytes, total, bytes.size - total)
            if (read < 0) break
            total += read
        }
        total
    }
    val content = String(bytes, 0, minOf(count, MAX_EXTERNAL_RESOURCE_BYTES), StandardCharsets.UTF_8)
    if (content.isEmpty()) return "(empty file)"
    if (count <= MAX_EXTERNAL_RESOURCE_BYTES) return content
    return "# File content truncated\n\n" +
        "The file is larger than ${MAX_EXTERNAL_RESOURCE_BYTES / 1024} KiB. " +
        "Only the first ${MAX_EXTERNAL_RESOURCE_BYTES / 1024} KiB is included.\n\n" +
        content
}

private fun showComposerPopup(
    host: ComposePanel,
    anchor: Rect,
    density: Float,
    size: Dimension,
    content: @Composable () -> Unit,
    onDismiss: () -> Unit,
): JBPopup {
    val popupContent = devEcoComposePanel(content).apply { makeTransparent() }
    val container = JPanel(BorderLayout()).apply {
        makeTransparent()
        preferredSize = size
        minimumSize = size
        maximumSize = size
        add(popupContent, BorderLayout.CENTER)
    }
    val popup = JBPopupFactory.getInstance()
        .createComponentPopupBuilder(container, popupContent)
        .setRequestFocus(false)
        .setFocusable(false)
        .setResizable(false)
        .setMovable(false)
        .setShowBorder(false)
        .setShowShadow(false)
        .setCancelOnClickOutside(true)
        .setCancelOnOtherWindowOpen(true)
        .setCancelOnWindowDeactivation(true)
        // Keep the platform popup window type. A NORMAL-level AWT window is
        // decorated by Windows 11 with a rounded system border, which showed
        // through the transparent area under the slash detail card.
        .setCancelKeyEnabled(false)
        .setFocusOwners(arrayOf(host))
        .setCancelCallback {
            onDismiss()
            true
        }
        .createPopup()
    popup.setSize(size)
    popup.content.makeTransparent()
    popup.show(RelativePoint(host, mentionPopupPoint(anchor, size, host.height, density)))
    WindowsPopupBorder.removeSystemBorder(popupContent)
    return popup
}

private fun JComponent.makeTransparent() {
    isOpaque = false
    background = java.awt.Color(0, 0, 0, 0)
    (this as? java.awt.Container)?.components?.forEach { child ->
        (child as? JComponent)?.makeTransparent()
    }
}

internal fun mentionPopupPoint(
    anchor: Rect,
    popupSize: Dimension,
    hostHeight: Int,
    density: Float,
): Point {
    val left = (anchor.left / density).roundToInt()
    val above = (anchor.top / density).roundToInt() - popupSize.height - MENTION_POPUP_GAP
    if (above >= 0) return Point(left, above)
    val below = (anchor.bottom / density).roundToInt() + MENTION_POPUP_GAP
    return Point(left, below.coerceAtMost((hostHeight - popupSize.height).coerceAtLeast(0)))
}

private const val MENTION_POPUP_GAP = 4

@Composable
private fun PendingPromptChip(
    preview: String,
    onRemove: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0x0DFFFFFF))
            .hoverable(interactionSource)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = org.jetbrains.jewel.ui.icons.AllIconsKeys.FileTypes.Text,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = Color(0xFF94A3B8),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = preview,
            color = Color(0xFF94A3B8),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 120.dp),
        )
        Spacer(Modifier.width(4.dp))
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(RoundedCornerShape(3.dp))
                .clickable { onRemove() }
                .handCursor(),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = org.jetbrains.jewel.ui.icons.AllIconsKeys.Actions.Close,
                contentDescription = "Remove",
                modifier = Modifier.size(10.dp),
                tint = Color(0xFF64748B),
            )
        }
    }
}
