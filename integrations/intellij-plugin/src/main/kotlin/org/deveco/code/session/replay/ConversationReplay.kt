package org.deveco.code.session.replay

import com.intellij.openapi.project.Project
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart

/**
 * Runtime-only aggregation for replayed USER content blocks and decoration metadata. ACP content
 * remains authoritative; local text and attachment decorations are consumed only while replaying.
 */
internal class ConversationReplay {
    private val lock = Any()

    private var syntheticMessageCount = 0
    private val inputsByMessageId = mutableMapOf<String, ConversationInput>()
    private val messageIndexById = mutableMapOf<String, Int>()
    private var lastNonTextMessageId: String? = null

    @Volatile
    var complete: Boolean = false
        private set

    @Volatile
    var userMessageCount = 0
        private set

    // Ordinal decoration adapter. PromptTurn persists typed text/context here so replay can
    // reconstruct Prompt parts; committed conversation state never depends on these maps.
    @Volatile
    var originalTexts: Map<Int, String> = emptyMap()
        private set

    @Volatile
    var fileReferences: Map<Int, List<FileReference>> = emptyMap()
        private set

    @Volatile
    var attachments: Map<Int, List<PromptPart>> = emptyMap()
        private set

    @Volatile
    var interruptedIndices: Set<Int> = emptySet()
        private set

    fun reset(project: Project, sessionId: String) {
        synchronized(lock) {
            val legacy = SessionStorage.isLegacyConversation(project, sessionId)
            syntheticMessageCount = 0
            inputsByMessageId.clear()
            messageIndexById.clear()
            lastNonTextMessageId = null
            complete = false
            userMessageCount = 0
            originalTexts = if (legacy) SessionStorage.loadOriginalTexts(project, sessionId) else emptyMap()
            fileReferences = if (legacy) SessionStorage.loadFileRefsByIndex(project, sessionId) else emptyMap()
            attachments = if (legacy) SessionStorage.loadAttachmentsByIndex(project, sessionId) else emptyMap()
            interruptedIndices = if (legacy) SessionStorage.loadInterruptedIndices(project, sessionId) else emptySet()
        }
    }

    fun markComplete() {
        complete = true
    }

    fun markIncomplete() {
        complete = false
    }

    fun acceptContent(messageId: String?, part: PromptPart): ReplayedUserMessage? = synchronized(lock) {
        val id = messageId ?: "USER-replay-${syntheticMessageCount++}"
        if (messageId == null && id == lastNonTextMessageId) return@synchronized null
        if (messageId == null) lastNonTextMessageId = id

        val existing = inputsByMessageId[id]
        val input = existing?.copy(
            prompt = Prompt(existing.prompt.parts + part, existing.prompt.expandedTextSnapshot),
        ) ?: ConversationInput.fromPrompt(
            id = id,
            prompt = Prompt(listOf(part)),
            createdAt = 0,
        )
        inputsByMessageId[id] = input
        ReplayedUserMessage(input = input, isNew = existing == null)
    }

    fun acceptTextIndex(messageId: String?, internalOnly: Boolean): Pair<Int, Boolean> = synchronized(lock) {
        val existing = messageId?.let(messageIndexById::get)
        if (existing != null) return@synchronized existing to false
        val index = if (internalOnly) -1 else userMessageCount++
        if (messageId != null) messageIndexById[messageId] = index
        index to true
    }

    fun acceptNonTextIndex(messageId: String?): Int? = synchronized(lock) {
        if (messageId == null || messageId == lastNonTextMessageId || messageId in messageIndexById) {
            return@synchronized null
        }
        lastNonTextMessageId = messageId
        val index = userMessageCount++
        messageIndexById[messageId] = index
        index
    }

    fun userIndex(messageId: String?): Int? = synchronized(lock) {
        messageId?.let(messageIndexById::get)
    }

    fun decorations(index: Int): Triple<String?, List<FileReference>, List<PromptPart>> = Triple(
        originalTexts[index],
        fileReferences[index].orEmpty(),
        attachments[index].orEmpty(),
    )

    fun clearRuntimeState() {
        synchronized(lock) {
            syntheticMessageCount = 0
            inputsByMessageId.clear()
            messageIndexById.clear()
            lastNonTextMessageId = null
            userMessageCount = 0
            originalTexts = emptyMap()
            fileReferences = emptyMap()
            attachments = emptyMap()
        }
    }
}

internal data class ReplayedUserMessage(val input: ConversationInput, val isNew: Boolean)
