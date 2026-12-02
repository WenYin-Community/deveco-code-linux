package org.deveco.code.session.model

import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput

internal const val SNAPSHOT_SYSTEM_ID_PREFIX = "SNAPSHOT-SYSTEM-"
internal const val PROVISIONAL_ERROR_ID_PREFIX = "PROVISIONAL-ERROR-"

// Legacy messages lack responseBody, so their old marker remains supported.
internal val CREDIT_EXHAUSTED_ERROR =
    Regex("CreditInsufficient|insufficient_credit|credits?[_\\s-]?exhausted", RegexOption.IGNORE_CASE)

/**
 * The localized display line for a credit-exhausted backend error, or null for
 * any other message. The raw cloud text carries the ASCII contract marker and
 * must not leak into the UI; every surface that shows a backend error text
 * (snapshot projection, replay fallback, turn-end card) maps through here so
 * all three stay consistent.
 */
internal fun localizedCreditExhaustedError(message: String?): String? =
    message?.takeIf { CREDIT_EXHAUSTED_ERROR.containsMatchIn(it) }
        ?.let { MyMessageBundle.message("session.error.creditExhausted") }

internal fun isCreditExhaustedItem(item: ConversationItem): Boolean =
    item is ConversationItem.System && (item.creditExhausted || localizedCreditExhaustedError(item.text) != null)

internal fun isCreditExhaustedError(message: String?, cloudType: Boolean = false): Boolean =
    cloudType || localizedCreditExhaustedError(message) != null

/**
 * Projects the backend's durable message snapshot into the same [ConversationItem] model used by the
 * ACP live stream. The snapshot owns final text, tool status, errors and completion times;
 * loaders may provide already-restored user-attachment metadata by ordinal.
 */
internal fun renderSessionSnapshot(
    snapshot: List<DevEcoHttpApi.SessionMessageTime>,
    localUsers: List<ConversationItem> = emptyList(),
    originalTexts: Map<Int, String> = emptyMap(),
    fileReferences: Map<Int, List<FileReference>> = emptyMap(),
    attachments: Map<Int, List<AttachmentItem>> = emptyMap(),
    previousItems: List<ConversationItem> = emptyList(),
): List<ConversationItem> {
    val ordered = orderSnapshotMessages(snapshot)
    val serverVisibleUserCount = ordered.count { it.hasVisibleUserParts() }
    val visibleLocalUsers = localUsers
        .mapNotNull { it as? ConversationItem.User }
        .filterNot { it.internalOnly }
    val alignedLocalUsers = visibleLocalUsers.take(serverVisibleUserCount)
    // Local replay rows are keyed by their own USER-<nanoTime> id while the
    // snapshot renders USER-<serverId>. Match them by the durable source id so
    // one server message cannot acquire two identities (and two bubbles).
    val localUsersBySourceId = buildMap {
        visibleLocalUsers.forEach { user ->
            val sourceMessageId = user.sourceMessageId?.takeIf { it.isNotBlank() } ?: return@forEach
            if (sourceMessageId !in this) put(sourceMessageId, user)
        }
    }
    val previousById = previousItems.associateBy { it.id }
    var visibleUserOrdinal = -1

    return ordered.flatMap { message ->
        when (message.role) {
            "user" -> {
                val ordinal = if (message.hasVisibleUserParts()) ++visibleUserOrdinal else null
                // Subtask and /debug turns own no visible USER bubble live or on
                // replay, yet their turns still delimit copy/footer attribution;
                // without this boundary a subtask answer copies together with the
                // preceding normal turn. Replay keys the same invisible boundary as
                // TURN-<server user id> (insertSubtaskTurnBoundaries), so ids dedupe
                // across the live→snapshot handover.
                val marker = if (message.isTurnMarkerUser()) {
                    listOf<ConversationItem>(
                        org.deveco.code.session.model.conversation.newTurnBoundary("TURN-${message.id}"),
                    )
                } else {
                    emptyList()
                }
                // Optimistic local prompts (no durable source id) still align by
                // ordinal; a snapshot landing between send and persistence can
                // briefly project both copies. Never let a source-linked local row
                // fall back to a different message's ordinal slot, and never read
                // that row's ordinal payload either.
                val ordinalUser = ordinal?.let(alignedLocalUsers::getOrNull)
                val ordinalRejected = ordinalUser != null &&
                    ordinalUser.sourceMessageId != null &&
                    ordinalUser.sourceMessageId != message.id
                val localUser = localUsersBySourceId[message.id]
                    ?: ordinalUser?.takeUnless { ordinalRejected }
                marker + renderUserSnapshot(
                    message,
                    ordinal,
                    localUser,
                    originalTexts,
                    fileReferences,
                    attachments,
                    ordinalPayloadAllowed = !ordinalRejected,
                )
            }

            "assistant" -> renderAssistantSnapshot(message, previousById)

            else -> renderSystemSnapshot(message)
        }
    }
}

/**
 * True for the user-message shapes that render as an invisible turn marker instead
 * of a bubble: subtask-part-only commands and /debug turns (both the marker-only
 * status|clear shape and sticky enter, whose synthetic text replays internal-only).
 * Mirrors [hasVisibleUserParts] semantics: derived from parts, not parser flags, so
 * the projection stays self-contained. Compaction-part-only messages are excluded —
 * their marker is the visible divider rendered by [renderSystemParts].
 */
private fun DevEcoHttpApi.SessionMessageTime.isTurnMarkerUser(): Boolean {
    val hasSubtask = parts.any { it.type == "subtask" } && !hasVisibleUserParts()
    val hasDebugState = parts.any { it.type == "debug-state" }
    return hasSubtask || hasDebugState
}

/**
 * Assistant messages are attached to the user message in [parentID]. The backend can persist
 * an assistant after later user prompts, so rendered turn order must follow parentID rather than
 * raw creation order.
 */
private fun orderSnapshotMessages(
    messages: List<DevEcoHttpApi.SessionMessageTime>,
): List<DevEcoHttpApi.SessionMessageTime> {
    val byTime = compareBy<DevEcoHttpApi.SessionMessageTime>({ it.createdAt }, { it.id })
    val users = messages.filter { it.role == "user" }.sortedWith(byTime)
    val children = messages.filter { it.role != "user" && it.parentID != null }.groupBy { it.parentID!! }
    val emitted = mutableSetOf<String>()

    val result = buildList {
        for (user in users) {
            add(user)
            emitted += user.id
            children[user.id].orEmpty().sortedWith(byTime).forEach { child ->
                add(child)
                emitted += child.id
            }
        }
        addAll(messages.filter { it.id !in emitted }.sortedWith(byTime))
    }
    return result
}

private fun renderUserSnapshot(
    message: DevEcoHttpApi.SessionMessageTime,
    ordinal: Int?,
    localUser: ConversationItem.User?,
    originalTexts: Map<Int, String>,
    fileReferences: Map<Int, List<FileReference>>,
    attachments: Map<Int, List<AttachmentItem>>,
    ordinalPayloadAllowed: Boolean,
): List<ConversationItem> {
    val visibleText = message.parts
        .filter { it.type == "text" && !it.data.bool("ignored") && !it.data.bool("synthetic") }
        .mapNotNull { it.data.str("text") }
        .filter { it.isNotBlank() }
        .joinToString("\n\n")
    val internalText = if (ordinal == null) {
        message.parts
            .filter { it.type == "text" && !it.data.bool("ignored") }
            .mapNotNull { it.data.str("text") }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    } else {
        ""
    }
    val displayText = if (ordinal == null) {
        internalText
    } else {
        localUser?.text?.takeIf { it.isNotBlank() }
            ?: originalTexts.takeIf { ordinalPayloadAllowed }?.get(ordinal)
            ?: visibleText
    }
    val userAttachments = localUser?.attachments?.takeIf { it.isNotEmpty() }
        ?: (if (ordinalPayloadAllowed) ordinal?.let { attachments[it] }.orEmpty() else emptyList())
    val userFileReferences = localUser?.fileReferences?.takeIf { it.isNotEmpty() }
        ?: (if (ordinalPayloadAllowed) ordinal?.let { fileReferences[it] }.orEmpty() else emptyList())
    val user = if (displayText.isNotBlank() || userAttachments.isNotEmpty() || userFileReferences.isNotEmpty()) {
        listOf(
            ConversationItem.user(
                id = if (ordinal != null && localUser != null) localUser.id else "USER-${message.id}",
                text = displayText,
                internalOnly = ordinal == null,
                attachments = userAttachments,
                fileReferences = userFileReferences,
                createdAt = message.createdAt,
                sourceMessageId = message.id,
            ).let { user ->
                if (userFileReferences.isEmpty()) {
                    user
                } else {
                    val draft = org.deveco.code.session.model.prompt.PromptDraft().apply {
                        text = displayText
                        userFileReferences.forEach { addFileReference(it) }
                    }
                    user.copy(
                        input = org.deveco.code.session.model.conversation.ConversationInput.fromPrompt(
                            id = user.id,
                            prompt = draft.snapshot(),
                            createdAt = message.createdAt,
                        ),
                    )
                }
            },
        )
    } else {
        emptyList()
    }
    return user + renderSystemParts(message.parts, message.id, message.createdAt)
}

private fun renderAssistantSnapshot(
    message: DevEcoHttpApi.SessionMessageTime,
    previousById: Map<String, ConversationItem>,
): List<ConversationItem> {
    val aborted = message.errorName == "MessageAbortedError"
    val credit = message.errorType == "CreditInsufficient"
    val errorText = when {
        aborted -> null
        message.errorMessage != null -> message.errorMessage
        message.errorName != null -> message.errorName
        else -> null
    }
    val primaryTextPartId = message.parts.firstOrNull {
        it.type == "text" && !it.data.bool("ignored") && !it.data.str("text").isNullOrBlank()
    }?.id
    val primaryReasoningPartId = message.parts.firstOrNull {
        it.type == "reasoning" && !it.data.str("text").isNullOrBlank()
    }?.id
    val duration = message.completedAt?.let { (it - message.createdAt).coerceAtLeast(0L) } ?: 0L
    val items = message.parts.flatMap { part ->
        when (part.type) {
            "text" -> part.data.str("text")
                ?.takeIf { it.isNotBlank() && !part.data.bool("ignored") }
                ?.let { text ->
                    listOf(
                        ConversationItem.agent(
                            id = if (part.id == primaryTextPartId) {
                                message.id
                            } else {
                                "agent-${message.id}-${part.id}"
                            },
                            text = text,
                            state = if (message.completedAt != null) {
                                org.deveco.code.session.model.conversation.AssistantContentState.Completed
                            } else {
                                org.deveco.code.session.model.conversation.AssistantContentState.Streaming
                            },
                            createdAt = message.createdAt,
                            completedAt = message.completedAt ?: 0L,
                            sourceMessageId = message.id,
                        ),
                    )
                }
                .orEmpty()

            "reasoning" -> part.data.str("text")
                ?.takeIf { it.isNotBlank() }
                ?.let { text ->
                    listOf(
                        ConversationItem.thought(
                            id = if (part.id == primaryReasoningPartId) {
                                "thought-${message.id}"
                            } else {
                                "thought-${message.id}-${part.id}"
                            },
                            text = text,
                            state = org.deveco.code.session.model.conversation.AssistantContentState.Completed,
                            createdAt = message.createdAt,
                            completedAt = message.completedAt ?: 0L,
                            sourceMessageId = message.id,
                        ),
                    )
                }
                .orEmpty()

            "tool" -> listOfNotNull(renderToolPart(part, previousById, message.id))

            else -> renderSystemParts(listOf(part), message.id, message.createdAt)
        }
    }
    val lastAgentIndex = items.indexOfLast { it is ConversationItem.Assistant.Text }
    val terminalItems = if (lastAgentIndex < 0) {
        items
    } else {
        items.mapIndexed { index, item ->
            if (index != lastAgentIndex) return@mapIndexed item
            (item as? ConversationItem.Assistant.Text)?.let { agent ->
                agent.setState(
                    when {
                        aborted -> org.deveco.code.session.model.conversation.AssistantContentState.Interrupted()

                        errorText != null -> org.deveco.code.session.model.conversation.AssistantContentState.Failed(
                            errorText,
                        )

                        message.completedAt == null ->
                            org.deveco.code.session.model.conversation.AssistantContentState.Streaming

                        else -> org.deveco.code.session.model.conversation.AssistantContentState.Completed
                    },
                )
                agent.setCreditExhausted(credit)
                agent.updateCompletedAt(message.completedAt ?: 0L)
                agent
            } ?: item
        }
    }
    if (lastAgentIndex >= 0 || (!aborted && errorText == null)) {
        return terminalItems
    }
    val creditText = if (credit) errorText else localizedCreditExhaustedError(errorText)
    if (creditText != null) {
        return terminalItems + ConversationItem.system(
            id = "$SNAPSHOT_SYSTEM_ID_PREFIX${message.id}",
            title = MyMessageBundle.message("session.message.system"),
            text = creditText,
            creditExhausted = credit,
            createdAt = message.createdAt,
            completedAt = message.completedAt ?: 0L,
            sourceMessageId = message.id,
        )
    }
    return terminalItems + ConversationItem.agent(
        id = message.id,
        text = "",
        state = when {
            aborted -> org.deveco.code.session.model.conversation.AssistantContentState.Interrupted()
            errorText != null -> org.deveco.code.session.model.conversation.AssistantContentState.Failed(errorText)
            message.completedAt == null -> org.deveco.code.session.model.conversation.AssistantContentState.Streaming
            else -> org.deveco.code.session.model.conversation.AssistantContentState.Completed
        },
        createdAt = message.createdAt,
        completedAt = message.completedAt ?: 0L,
        sourceMessageId = message.id,
    )
}

internal fun DevEcoHttpApi.SessionMessageTime.hasVisibleUserParts(): Boolean = role == "user" && parts.any { part ->
    (part.type == "text" || part.type == "file") &&
        !part.data.bool("synthetic") &&
        !part.data.bool("ignored")
}

/**
 * Reinserts local-only rows at the position they occupied before a snapshot replaced
 * the server-backed portion of the timeline.
 */
internal fun mergeSnapshotItems(
    rendered: List<ConversationItem>,
    previousItems: List<ConversationItem>,
    localItems: List<ConversationItem>,
): List<ConversationItem> {
    val remainingLocalItems = localItems.filterNot { item ->
        item.id.startsWith(PROVISIONAL_ERROR_ID_PREFIX) && rendered.any(::isCreditExhaustedItem)
    }
    if (remainingLocalItems.isEmpty()) return rendered
    val originalIndexById = previousItems.mapIndexed { index, item -> item.id to index }.toMap()
    val merged = rendered.toMutableList()
    remainingLocalItems
        .filter { item ->
            merged.none { existing ->
                existing.id == item.id ||
                    (existing is ConversationItem.User && item is ConversationItem.User &&
                        !item.sourceMessageId.isNullOrBlank() &&
                        item.sourceMessageId == existing.sourceMessageId)
            }
        }
        .sortedByDescending { originalIndexById[it.id] ?: Int.MAX_VALUE }
        .forEach { item ->
            val originalIndex = originalIndexById[item.id]
            val anchorAfter = originalIndex?.let { index ->
                previousItems.drop(index + 1).firstOrNull { candidate ->
                    merged.any { it.id == candidate.id }
                }
            }
            val anchorBefore = originalIndex?.let { index ->
                previousItems.take(index).asReversed().firstOrNull { candidate ->
                    merged.any { it.id == candidate.id }
                }
            }
            val insertAt = anchorAfter?.let { anchor ->
                merged.indexOfFirst { it.id == anchor.id }
            } ?: anchorBefore?.let { anchor ->
                merged.indexOfFirst { it.id == anchor.id } + 1
            } ?: merged.size
            merged.add(insertAt, item)
        }
    return merged
}

private fun renderToolPart(
    part: DevEcoHttpApi.SessionPart,
    previousById: Map<String, ConversationItem>,
    sourceMessageId: String,
): ConversationItem? {
    val callID = part.data.str("callID") ?: return null
    val toolName = part.data.str("tool").orEmpty()
    val state = part.data.obj("state") ?: return null
    val status = when (state.str("status")) {
        "pending" -> ToolCallStatus.PENDING
        "running" -> ToolCallStatus.IN_PROGRESS
        "completed" -> ToolCallStatus.COMPLETED
        "error" -> ToolCallStatus.FAILED
        else -> null
    }
    val input = state.obj("input")
    val output = if (toolName.equals("read", ignoreCase = true)) {
        state.obj("metadata")?.obj("display")?.str("text")
            ?: state.str("output")
            ?: state.str("error")
            ?: state.str("raw").orEmpty()
    } else {
        state.str("output") ?: state.str("error") ?: state.str("raw").orEmpty()
    }
    val id = "tool-$callID"
    val previous = previousById[id]
    // Error/abort states drop the persisted title along with metadata; keep
    // whatever the live item already showed instead of regressing to the bare
    // tool name ("task") on the live-to-snapshot handover after a stop. Across
    // restarts there is no live item, but the task input survives error states
    // and its description is the title's original source.
    val title = state.str("title")
        ?: (previous as? ToolItem)?.displayTitle()?.takeIf { it.isNotBlank() && !it.equals(toolName, ignoreCase = true) }
        ?: state.obj("input")?.str("description")?.takeIf { it.isNotBlank() }
        ?: toolName.takeIf { it.isNotBlank() }
        ?: MyMessageBundle.message("session.tool.call")
    val kind = toolKind(toolName)
    val path = AcpToolInputParser.readOutputPath(state)
        ?: AcpToolInputParser.readPath(input)
        ?: previous?.toolCall()?.let(::previousToolPath)
    val native = com.agentclientprotocol.model.SessionUpdate.ToolCall(
        toolCallId = com.agentclientprotocol.model.ToolCallId(callID),
        title = title,
        kind = kind,
        status = status,
        content = listOf(
            com.agentclientprotocol.model.ToolCallContent.Content(
                com.agentclientprotocol.model.ContentBlock.Text(output),
            ),
        ),
        locations = listOfNotNull(path?.let { com.agentclientprotocol.model.ToolCallLocation(path = it) }),
        rawInput = input,
        rawOutput = state,
        _meta = toolName.takeIf { it.isNotBlank() }?.let {
            JsonObject(mapOf("tool_name" to JsonPrimitive(it)))
        },
    )
    return when (kind) {
        ToolKind.EDIT, ToolKind.DELETE -> ConversationItem.Assistant.ToolItem.FileMutation(
            native = native,
            createdAt = state.long("time", "start") ?: 0L,
            completedAt = state.long("time", "end") ?: 0L,
            backgroundMerged = (previous as? ConversationItem.Assistant.ToolItem)?.backgroundMerged == true,
            sourceMessageId = sourceMessageId,
        ).apply {
            setFileEdits(
                (previous as? ConversationItem.Assistant.ToolItem.FileMutation)?.fileEdits.orEmpty(),
            )
        }

        else -> ConversationItem.Assistant.ToolItem.Generic(
            native = native,
            createdAt = state.long("time", "start") ?: 0L,
            completedAt = state.long("time", "end") ?: 0L,
            backgroundMerged = (previous as? ConversationItem.Assistant.ToolItem)?.backgroundMerged == true,
            sourceMessageId = sourceMessageId,
        )
    }
}

private fun previousToolPath(tool: ToolItem): String? = AcpToolInputParser.readOutputPath(tool.rawOutput())
    ?: tool.locations().firstOrNull()?.path?.takeIf { it.isNotBlank() }
    ?: AcpToolInputParser.readPath(tool.rawInput())

private fun renderSystemSnapshot(message: DevEcoHttpApi.SessionMessageTime): List<ConversationItem> {
    val text = message.parts
        .filter { it.type == "text" }
        .mapNotNull { it.data.str("text") }
        .filter { it.isNotBlank() }
        .joinToString("\n\n")
        .ifBlank { message.errorMessage ?: message.errorName.orEmpty() }
    return if (text.isBlank()) {
        emptyList()
    } else {
        listOf(
            ConversationItem.system(
                id = "$SNAPSHOT_SYSTEM_ID_PREFIX${message.id}",
                title = MyMessageBundle.message("session.message.system"),
                text = text,
                createdAt = message.createdAt,
                completedAt = message.completedAt ?: 0L,
                sourceMessageId = message.id,
            ),
        )
    }
}

private fun renderSystemParts(
    parts: List<DevEcoHttpApi.SessionPart>,
    sourceMessageId: String?,
    messageCreatedAt: Long,
): List<ConversationItem> = parts.mapNotNull { part ->
    when (part.type) {
        // TUI parity: a /compact turn renders as the "Compaction" divider that
        // doubles as the turn boundary — the same row live (appendCompactionDividerNow)
        // and replay (withCompactionDividers) draw, keyed TURN-<server user id> so
        // the ids dedupe across the live→snapshot handover. A plain SYSTEM card
        // here would neither divide turns nor match the live marker, and keeping
        // both projections would show the compaction twice after a snapshot apply.
        "compaction" -> ConversationItem.system(
            id = sourceMessageId?.let { "TURN-$it" } ?: "$SNAPSHOT_SYSTEM_ID_PREFIX${part.id}",
            title = "",
            text = "",
            turnBoundary = true,
            compactionDivider = true,
            createdAt = part.data.long("time", "created") ?: messageCreatedAt,
            completedAt = part.data.long("time", "completed") ?: 0L,
            sourceMessageId = sourceMessageId,
        )

        "retry" -> {
            val message = part.data.obj("error")?.str("message") ?: return@mapNotNull null
            ConversationItem.system(
                id = "$SNAPSHOT_SYSTEM_ID_PREFIX${part.id}",
                title = MyMessageBundle.message("session.retry.title"),
                text = message,
                createdAt = part.data.long("time", "created") ?: 0L,
                sourceMessageId = sourceMessageId,
            )
        }

        else -> null
    }
}

/**
 * Local SYSTEM rows a snapshot apply must reinsert verbatim (send failures,
 * permission prompts, debug marker cards). Turn markers and compaction dividers
 * are excluded: the durable snapshot re-projects them from the persisted
 * subtask/compaction/debug-state user messages, so keeping the live copies would
 * double every marker after a live→snapshot handover.
 */
internal fun snapshotLocalSystemRows(messages: List<ConversationItem>): List<ConversationItem> = messages.filter {
    // The prompt-complete snapshot can arrive before the last-error read-back.
    // Keep only the specialized credit card across that handover; ordinary
    // provisional errors remain owned by the durable snapshot projection.
    it is ConversationItem.System &&
        !it.turnBoundary &&
        !it.compactionDivider &&
        !it.id.startsWith(SNAPSHOT_SYSTEM_ID_PREFIX) &&
        (!it.id.startsWith(PROVISIONAL_ERROR_ID_PREFIX) || isCreditExhaustedItem(it))
}

internal fun toolKind(name: String): ToolKind = when (name.lowercase()) {
    "bash", "shell" -> ToolKind.EXECUTE
    "webfetch" -> ToolKind.FETCH
    "edit", "apply_patch", "patch", "write" -> ToolKind.EDIT
    "grep", "glob", "context", "context7_resolve_library_id", "context7_get_library_docs" -> ToolKind.SEARCH
    "read" -> ToolKind.READ
    "task" -> ToolKind.THINK
    "move", "rename" -> ToolKind.MOVE
    "delete", "remove" -> ToolKind.DELETE
    else -> ToolKind.OTHER
}

private fun JsonObject.str(key: String): String? = this[key]
    ?.takeIf { it is JsonPrimitive }
    ?.jsonPrimitive
    ?.contentOrNull
    ?.takeIf { it.isNotBlank() }

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.bool(key: String): Boolean =
    (this[key]?.takeIf { it is JsonPrimitive }?.jsonPrimitive?.booleanOrNull == true)

private fun JsonObject.long(vararg path: String): Long? {
    var value: JsonObject = this
    path.dropLast(1).forEach { key ->
        value = value.obj(key) ?: return null
    }
    return (value[path.last()] as? JsonPrimitive)?.jsonPrimitive?.contentOrNull?.toLongOrNull()
}
