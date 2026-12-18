package org.deveco.code.session.model

import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.toFileReferences
import org.deveco.code.session.panel.PanelState

internal data class SessionViewState(
    val anchorMessageId: String?,
    val firstVisibleItemIndex: Int,
    val firstVisibleItemOffset: Int,
    val followTail: Boolean,
    val expandedThoughts: Map<String, Boolean>,
    val expandedTools: Map<String, Boolean>,
    val previewFilePath: String?,
    val previewLine: Int?,
    val previewOffset: Int?,
    val previewLimit: Int?,
    val previewProportion: Float,
    val draft: String = "",
    val promptParts: List<PromptPart> = emptyList(),
    val textFollowsContext: Boolean = false,
    // Last model explicitly picked in this session (qualified
    // "providerId/modelId"). Memory-only, same lifetime as the draft: it
    // survives controller disposal within the IDE process and restores the
    // pick on reload — the backend recomputes a zero-message session's model
    // back to its default, losing a selection that was never exercised by a
    // prompt.
    val selectedModelId: String? = null,
    val selectedEffortId: String? = null,
    val permissionModeId: String? = null,
    // Extension panel (§7.8): per session, persisted with the draft. Null means
    // this session never opened the panel (or predates panel persistence).
    val panel: PanelState? = null,
    val promptBookmarks: Set<String> = emptySet(),
    val viewedTurnIds: Set<String> = emptySet(),
    val findQuery: String = "",
    val queuedPrompts: List<QueuedPrompt> = emptyList(),
) {
    companion object {
        fun initial() = SessionViewState(
            anchorMessageId = null,
            firstVisibleItemIndex = 0,
            firstVisibleItemOffset = 0,
            followTail = true,
            expandedThoughts = emptyMap(),
            expandedTools = emptyMap(),
            previewFilePath = null,
            previewLine = null,
            previewOffset = null,
            previewLimit = null,
            previewProportion = 0f,
        )
    }
}

internal data class QueuedPrompt(val id: String, val text: String, val parts: List<PromptPart> = emptyList()) {
    val prompt: Prompt get() = Prompt(parts)
    val attachments: List<PromptPart> get() = prompt.attachmentParts
    val fileReferences: List<FileReference> get() = prompt.toFileReferences()
}

internal data class SessionViewportState(
    val anchorMessageId: String?,
    val firstVisibleItemIndex: Int,
    val firstVisibleItemOffset: Int,
    val followTail: Boolean,
)
