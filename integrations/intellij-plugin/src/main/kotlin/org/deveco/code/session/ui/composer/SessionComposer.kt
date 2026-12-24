package org.deveco.code.session.ui.composer

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.ExperimentalTextApi
import com.intellij.openapi.vfs.LocalFileSystem
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.platform.LocalDevEcoComposeFocusLost
import org.deveco.code.settings.ComposerSettingsStore
import org.deveco.code.settings.RunningPromptMode
import org.deveco.code.session.SessionController
import org.deveco.code.session.ui.messages.CreditExhaustedBanner
import org.deveco.code.util.openProductSettings
import com.intellij.openapi.project.Project
import androidx.compose.ui.graphics.Color

internal fun buildComposerPrompt(
    slashCommand: ComposerSlashCommand?,
    input: String,
): String = listOfNotNull(
    slashCommand?.let { "/${it.name}" },
    input.trim().takeIf { it.isNotEmpty() },
).joinToString(" ")

@OptIn(ExperimentalTextApi::class)
@Composable
internal fun SessionComposer(
    controller: SessionController,
    project: Project,
    background: Color,
    muted: Color,
    accent: Color,
    initialDraft: String,
    onDraftChanged: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenFind: (() -> Unit)? = null,
    focusRequestTick: Int = 0,
    dragOverHighlight: Boolean = false,
    suggestionPreview: String? = null,
    pendingSuggestion: String? = null,
    onPendingSuggestionConsumed: () -> Unit = {},
) {
    // This String state mirrors the composer field for logic and drafts; the field
    // itself is a state-based BasicTextField (see ComposerContent), whose internal
    // buffer takes IME events directly and exposes explicit selection edits for
    // programmatic writes (CMP-9380 / JBR-9928 only corrupt the TextFieldValue
    // overload, not this path).
    var input by remember(controller.sessionId) { mutableStateOf(initialDraft) }
    var slashCommand by remember(controller.sessionId) { mutableStateOf<ComposerSlashCommand?>(null) }
    var viewerBytes by remember(controller.sessionId) { mutableStateOf<ByteArray?>(null) }
    val draft = controller.chatSession.draft
    val creditNotice = controller.conversationThread.latestTurnCreditExhaustionNotice()
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val composeFocusLost = LocalDevEcoComposeFocusLost.current

    LaunchedEffect(focusRequester, focusRequestTick) {
        focusRequester.requestFocus()
    }

    LaunchedEffect(composeFocusLost) {
        if (composeFocusLost) focusManager.clearFocus(force = true)
    }

    // A prompt dropped during attachment prep (stop before dispatch) comes
    // back: restore its text only into an empty input, mirroring the TUI's
    // interrupt-before-output recall — never clobber content typed meanwhile.
    // Attachment/file chips reappear via controller state on their own.
    LaunchedEffect(controller.chatSession.restoreDraft) {
        val restoredText = controller.chatSession.restoreDraft ?: return@LaunchedEffect
        controller.chatSession.restoreDraft = null
        // TUI parity (prompt/index.tsx: `if (savedPrompt && !store.prompt.input)`):
        // never clobber text typed meanwhile — the retracted prompt stays
        // recoverable from the Up/Down prompt history. Attachment/file-ref chips
        // are re-added regardless (recallDroppedPrompt): re-picking images costs
        // more than a chip mixed into a fresh draft, and history holds them too.
        if (input.isEmpty()) {
            input = restoredText
            onDraftChanged(restoredText)
            focusRequester.requestFocus()
        }
    }

    LaunchedEffect(controller.queuedPromptToEdit) {
        val queued = controller.queuedPromptToEdit ?: return@LaunchedEffect
        controller.queuedPromptToEdit = null
        val currentPrompt = buildComposerPrompt(slashCommand, input)
        if (currentPrompt.isNotBlank() || draft.parts.isNotEmpty()) {
            controller.enqueuePrompt(
                resolveMentions(project, currentPrompt),
                draft.parts.toList(),
            )
        }
        draft.clear()
        draft.text = queued.text
        queued.parts.forEach(draft::addContextPart)
        input = queued.text
        slashCommand = null
        onDraftChanged(queued.text)
        focusRequester.requestFocus()
    }

    // A clicked suggestion capsule is dropped into the composer as editable text
    // (never sent automatically); the composer owns the real text, so the hover
    // preview that showed it is simply replaced by this committed write.
    LaunchedEffect(pendingSuggestion) {
        val text = pendingSuggestion ?: return@LaunchedEffect
        input = text
        slashCommand = null
        onDraftChanged(text)
        onPendingSuggestionConsumed()
        focusRequester.requestFocus()
    }

    fun clearComposer() {
        input = ""
        slashCommand = null
        draft.clear()
        onDraftChanged("")
        focusRequester.requestFocus()
    }

    fun send() {
        val promptText = buildComposerPrompt(slashCommand, input)
        if (promptText.isEmpty() && draft.parts.isEmpty() &&
            controller.chatSession.pendingPromptDraft == null
        ) return
        if (isBareAgentCommand(promptText)) {
            focusRequester.requestFocus()
            return
        }
        if (promptText.startsWith("/")) recordRecentSlashCommand(project, promptText)
        // "/new" is client-side navigation, not a prompt: the slash popup only inserts
        // it, so creating the session here keeps selection and send consistent.
        if (promptText == "/new") {
            clearComposer()
            DevEcoSessionActions.forProject(project).newSession()
            return
        }
        if (controller.responding || controller.serverTurn) {
            val pending = controller.chatSession.pendingPromptDraft
            val queuedText = listOfNotNull(
                pending?.text?.trim()?.takeIf { it.isNotEmpty() },
                promptText.takeIf { it.isNotEmpty() },
            ).joinToString("\n\n")
            val queuedParts = buildList {
                if (pending != null) addAll(pending.parts)
                addAll(draft.parts)
            }
            if (ComposerSettingsStore.readRunningPromptMode() == RunningPromptMode.INTERJECT) {
                controller.interjectPrompt(
                    resolveMentions(project, queuedText),
                    queuedParts,
                )
            } else {
                controller.enqueuePrompt(
                    resolveMentions(project, queuedText),
                    queuedParts,
                )
            }
            controller.chatSession.clearPendingPromptDraft()
            clearComposer()
            return
        }
        if (!controller.ready || controller.memoryLimitReached) return
        controller.sendPrompt(resolveMentions(project, promptText))
        clearComposer()
    }

    val sendEnabled = controller.ready && !controller.memoryLimitReached &&
        !isBareAgentCommand(buildComposerPrompt(slashCommand, input)) &&
        (
            input.isNotBlank() || slashCommand != null || draft.parts.isNotEmpty() ||
                controller.chatSession.pendingPromptDraft != null
            )

    ComposerContent(
        controller = controller,
        project = project,
        background = background,
        muted = muted,
        accent = accent,
        input = input,
        onInputChanged = { input = it },
        placeholder = org.deveco.code.MyMessageBundle.message("session.composer.placeholder"),
        suggestionPreview = suggestionPreview,
        enabled = !controller.memoryLimitReached,
        onSend = { send() },
        onStop = { controller.stopSession() },
        sendEnabled = sendEnabled,
        isResponding = controller.responding || controller.serverTurn,
        onPreviewImage = { viewerBytes = it },
        onDraftChanged = onDraftChanged,
        onOpenUrl = onOpenUrl,
        onOpenFind = onOpenFind,
        dragOverHighlight = dragOverHighlight,
        focusRequester = focusRequester,
        selectedSlashCommand = slashCommand,
        onSlashCommandSelected = { slashCommand = it },
        onClearSlashCommand = { slashCommand = null },
        topNotice = if (creditNotice != null) {
            {
                CreditExhaustedBanner(
                    cloudMessage = creditNotice.message,
                    onViewBenefits = { controller.openAiBenefits() },
                    onConfigureModel = { project.openProductSettings("ai.coding.models") },
                )
            }
        } else {
            null
        },
    )

    // Image viewer popup —shown when user clicks a thumbnail (in composer or chat messages).
    val currentViewerBytes = viewerBytes
    if (currentViewerBytes != null) {
        ImageViewerPopup(
            imageBytes = currentViewerBytes,
            onDismiss = { viewerBytes = null },
        )
    }
}

internal fun resolveMentions(project: Project, text: String): String {
    val pattern = Regex("@(\\S+)")
    val baseDir = project.basePath ?: return text
    return pattern.replace(text) { match ->
        val relPath = match.groupValues[1]
        val fullPath = if (java.io.File(relPath).isAbsolute) relPath else "$baseDir/$relPath"
        val file = LocalFileSystem.getInstance().findFileByPath(fullPath)
        if (file != null) {
            "@$fullPath"
        } else {
            match.value
        }
    }
}
