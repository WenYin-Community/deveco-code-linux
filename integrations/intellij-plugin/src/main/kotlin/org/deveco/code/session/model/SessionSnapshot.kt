package org.deveco.code.session.model

import com.agentclientprotocol.model.ToolCallStatus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.CREDIT_INSUFFICIENT_ERROR_TYPE
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.isTodoTool
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.toolItemFrom
import org.deveco.code.session.model.prompt.PromptAudience
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.devecoContextUriTitle
import org.deveco.code.session.model.prompt.withTextAudience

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
internal fun localizedCreditExhaustedError(message: String?): String? = message?.takeIf {
    CREDIT_EXHAUSTED_ERROR.containsMatchIn(it) ||
        it == MyMessageBundle.message("session.error.creditExhausted")
}
    ?.let { MyMessageBundle.message("session.error.creditExhausted") }

internal fun isCreditExhaustedItem(item: ConversationItem): Boolean =
    item is ConversationItem.System && (item.creditExhausted || localizedCreditExhaustedError(item.text) != null)

/** A credit turn may surface as a standalone card or as the answer footer. */
internal fun isCreditExhaustionSurface(item: ConversationItem): Boolean = isCreditExhaustedItem(item) ||
    (
        item is ConversationItem.Assistant.Text &&
            (item.creditExhausted || localizedCreditExhaustedError(item.errorText) != null)
        )

internal fun isCreditExhaustedError(message: String?, cloudType: Boolean = false): Boolean =
    cloudType || localizedCreditExhaustedError(message) != null

// The gateway's canonical English summaries, used when it sends no prose of its own.
// Mirrors `CREDIT_FAILURES` in packages/opencode/src/provider/error.ts: they are not
// user-facing copy, so the credit card renders the localized line instead of them.
private val CREDIT_CANONICAL_MESSAGES = setOf(
    "Credits exhausted",
    "AI credits are unavailable",
    "AI credit service is unavailable",
)

/**
 * Card text for a durable credit failure.
 *
 * A localized line or real gateway prose is user-facing and wins; the canonical English
 * summaries (and a blank message) fall back to the localized line so a Chinese IDE never
 * renders "AI credits are unavailable".
 */
internal fun creditCardText(errorText: String?): String {
    localizedCreditExhaustedError(errorText)?.let { return it }
    if (errorText != null && errorText.isNotBlank() && errorText !in CREDIT_CANONICAL_MESSAGES) return errorText
    return MyMessageBundle.message("session.error.creditExhausted")
}

/**
 * Gateway error types that all mean the account cannot serve a model request for
 * credit reasons. The gateway grew from a single [CREDIT_INSUFFICIENT_ERROR_TYPE]
 * to several and still emits the raw `CreditExhausted` alias, so every surface
 * that decides "this is a credit failure" reads this one list instead of
 * comparing against a single type and drifting.
 */
private val CREDIT_FAILURE_ERROR_TYPES = setOf(
    CREDIT_INSUFFICIENT_ERROR_TYPE,
    "CreditExhausted",
    "CreditAccountNotFound",
    "CreditAccountUnavailable",
    "CreditServiceUnavailable",
)

internal fun isCreditFailureType(errorType: String?): Boolean =
    errorType != null && errorType in CREDIT_FAILURE_ERROR_TYPES

/**
 * Projects the backend's durable message snapshot into the same [ConversationItem] model used by the
 * ACP live stream. The snapshot owns final text, tool status, errors and completion times;
 * loaders may provide already-restored user-attachment metadata by ordinal.
 */
internal data class SnapshotProjection(val items: List<ConversationItem>, val origins: Map<String, String>)

internal data class SnapshotPlan(
    val canonical: List<ConversationItem>,
    val merged: List<ConversationItem>,
    val origins: Map<String, String>,
)

internal fun renderSessionSnapshot(
    snapshot: List<DevEcoHttpApi.SessionMessageTime>,
    localUsers: List<ConversationItem> = emptyList(),
    originalTexts: Map<Int, String> = emptyMap(),
    fileReferences: Map<Int, List<FileReference>> = emptyMap(),
    attachments: Map<Int, List<PromptPart>> = emptyMap(),
    restoreTypedText: (String) -> String? = { null },
    previousItems: List<ConversationItem> = emptyList(),
    localOrigins: Map<String, String> = emptyMap(),
): List<ConversationItem> = renderSessionSnapshotWithOrigins(
    snapshot = snapshot,
    localUsers = localUsers,
    originalTexts = originalTexts,
    fileReferences = fileReferences,
    attachments = attachments,
    restoreTypedText = restoreTypedText,
    previousItems = previousItems,
    localOrigins = localOrigins,
).items

internal fun renderSessionSnapshotWithOrigins(
    snapshot: List<DevEcoHttpApi.SessionMessageTime>,
    localUsers: List<ConversationItem> = emptyList(),
    originalTexts: Map<Int, String> = emptyMap(),
    fileReferences: Map<Int, List<FileReference>> = emptyMap(),
    attachments: Map<Int, List<PromptPart>> = emptyMap(),
    restoreTypedText: (String) -> String? = { null },
    previousItems: List<ConversationItem> = emptyList(),
    localOrigins: Map<String, String> = emptyMap(),
): SnapshotProjection {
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
            val sourceMessageId = localOrigins[user.id]?.takeIf { it.isNotBlank() } ?: return@forEach
            if (sourceMessageId !in this) put(sourceMessageId, user)
        }
    }
    val previousById = previousItems.associateBy { it.id }
    val origins = mutableMapOf<String, String>()
    var visibleUserOrdinal = -1

    val items = ordered.flatMap { message ->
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
                        org.deveco.code.session.model.conversation.newTurnBoundary(
                            id = "TURN-${message.id}",
                            createdAt = message.createdAt,
                        )
                            .also { origins[it.id] = message.id },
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
                    localOrigins[ordinalUser.id]?.let { it != message.id } == true
                val localUser = localUsersBySourceId[message.id]
                    ?: ordinalUser?.takeUnless { ordinalRejected }
                marker + renderUserSnapshot(
                    message,
                    ordinal,
                    localUser,
                    originalTexts,
                    fileReferences,
                    attachments,
                    restoreTypedText,
                    origins,
                    ordinalPayloadAllowed = !ordinalRejected,
                )
            }

            "assistant" -> renderAssistantSnapshot(message, previousById, origins)

            else -> renderSystemSnapshot(message, origins)
        }
    }
    return SnapshotProjection(items, origins)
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
    val byId = messages.associateBy { it.id }
    val userIds = users.mapTo(mutableSetOf()) { it.id }

    fun ownerUserId(message: DevEcoHttpApi.SessionMessageTime): String? {
        if (message.role == "user") return message.id
        val visited = mutableSetOf<String>()
        var parentId = message.parentID
        while (parentId != null && visited.add(parentId)) {
            if (parentId in userIds) return parentId
            parentId = byId[parentId]?.parentID
        }
        return users.lastOrNull { it.createdAt <= message.createdAt }?.id
    }

    val owned = mutableMapOf<String, MutableList<DevEcoHttpApi.SessionMessageTime>>()
    val unowned = mutableListOf<DevEcoHttpApi.SessionMessageTime>()
    messages.filter { it.role != "user" }.forEach { message ->
        val ownerId = ownerUserId(message)
        if (ownerId == null) {
            unowned += message
        } else {
            owned.getOrPut(ownerId, ::mutableListOf) += message
        }
    }

    return buildList {
        addAll(unowned.sortedWith(byTime))
        users.forEach { user ->
            add(user)
            owned[user.id].orEmpty().sortedWith(byTime).forEach { child ->
                add(child)
            }
        }
    }
}

private fun renderUserSnapshot(
    message: DevEcoHttpApi.SessionMessageTime,
    ordinal: Int?,
    localUser: ConversationItem.User?,
    originalTexts: Map<Int, String>,
    fileReferences: Map<Int, List<FileReference>>,
    attachments: Map<Int, List<PromptPart>>,
    restoreTypedText: (String) -> String?,
    origins: MutableMap<String, String>,
    ordinalPayloadAllowed: Boolean,
): List<ConversationItem> {
    val visibleText = message.parts
        .filter {
            it.type == "text" &&
                !it.data.bool("ignored") &&
                !it.data.bool("synthetic") &&
                it.devecoResourceUri() == null
        }
        .mapNotNull { it.data.str("text") }
        .filter { it.isNotBlank() }
        .joinToString("\n\n")
    val internalText = if (ordinal == null) {
        message.parts
            .filter {
                it.type == "text" &&
                    !it.data.bool("ignored") &&
                    it.devecoResourceUri() == null
            }
            .mapNotNull { it.data.str("text") }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    } else {
        ""
    }
    val pluginCachedDisplayText = if (ordinal == null) {
        null
    } else {
        localUser?.pluginCachedDisplayText
            ?: originalTexts.takeIf { ordinalPayloadAllowed && localUser == null }?.get(ordinal)
    }
    val originalText = if (ordinal == null) {
        null
    } else {
        localUser?.text?.takeIf { it.isNotBlank() }
            ?: originalTexts.takeIf { ordinalPayloadAllowed }?.get(ordinal)
    }
    val restoredSkillText = if (ordinal == null) null else restoreTypedText(visibleText)
    val typedText = when {
        ordinal == null -> restoreTypedText(internalText) ?: internalText
        pluginCachedDisplayText != null -> pluginCachedDisplayText
        originalText != null -> originalText
        restoredSkillText != null -> restoredSkillText
        else -> visibleText
    }
    val expandedTextSnapshot = ordinal?.let {
        visibleText.takeIf {
            pluginCachedDisplayText == null &&
                restoredSkillText == null &&
                it.isNotBlank() &&
                it != typedText
        }
    }
    val userAttachments = localUser?.attachments?.takeIf { it.isNotEmpty() }
        ?: (if (ordinalPayloadAllowed) ordinal?.let { attachments[it] }.orEmpty() else emptyList())
            .ifEmpty { message.parts.mapNotNull(DevEcoHttpApi.SessionPart::toDevecoResourceAttachment) }
    val userFileReferences = localUser?.fileReferences?.takeIf { it.isNotEmpty() }
        ?: (if (ordinalPayloadAllowed) ordinal?.let { fileReferences[it] }.orEmpty() else emptyList())
    val user = if (typedText.isNotBlank() || userAttachments.isNotEmpty() || userFileReferences.isNotEmpty()) {
        val input = ConversationInput.fromPrompt(
            id = if (ordinal != null && localUser != null) localUser.id else "USER-${message.id}",
            prompt = PromptDraft().apply {
                text = typedText
                userFileReferences.forEach(::addFileReference)
                userAttachments.forEach(::addContextPart)
                val localLeadingPart = localUser?.input?.prompt?.userVisibleParts?.firstOrNull()
                val contextBeforeText = if (localLeadingPart != null) {
                    localLeadingPart !is PromptPart.Text
                } else {
                    message.parts.firstOrNull { !it.data.bool("ignored") }?.type
                        ?.let { it != "text" } ?: false
                }
                if (contextBeforeText) {
                    putTextAfterContext()
                }
            }.snapshot(expandedTextSnapshot = expandedTextSnapshot)
                .let { if (ordinal == null) it.withTextAudience(PromptAudience.ASSISTANT) else it },
            createdAt = message.createdAt,
        )
        listOf(
            ConversationItem.user(
                input = input,
                internalOnly = ordinal == null,
                pluginCachedDisplayText = pluginCachedDisplayText,
            )
                .also { origins[it.id] = message.id },
        )
    } else {
        emptyList()
    }
    return user + renderSystemParts(message.parts, message.id, message.createdAt, origins)
}

private fun renderAssistantSnapshot(
    message: DevEcoHttpApi.SessionMessageTime,
    previousById: Map<String, ConversationItem>,
    origins: MutableMap<String, String>,
): List<ConversationItem> {
    val aborted = message.errorName == "MessageAbortedError"
    val credit = isCreditFailureType(message.errorType)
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
                        ).also { origins[it.id] = message.id },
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
                            state = if (message.completedAt != null) {
                                org.deveco.code.session.model.conversation.AssistantContentState.Completed
                            } else {
                                org.deveco.code.session.model.conversation.AssistantContentState.Streaming
                            },
                            createdAt = message.createdAt,
                            completedAt = message.completedAt ?: 0L,
                        ).also { origins[it.id] = message.id },
                    )
                }
                .orEmpty()

            "tool" -> listOfNotNull(renderToolPart(part, previousById, message.id, origins))

            else -> renderSystemParts(listOf(part), message.id, message.createdAt, origins)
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

                        // A snapshot fetched mid-stream has no completedAt; keep the live streaming state.
                        message.completedAt == null ->
                            org.deveco.code.session.model.conversation.AssistantContentState.Streaming

                        else -> org.deveco.code.session.model.conversation.AssistantContentState.Completed
                    },
                )
                agent.updateCompletedAt(
                    if (aborted ||
                        errorText != null
                    ) {
                        System.currentTimeMillis()
                    } else {
                        message.completedAt ?: 0L
                    },
                )
                agent.setCreditExhausted(credit)
                agent
            } ?: item
        }
    }
    if (lastAgentIndex >= 0 || (!aborted && errorText == null)) {
        return terminalItems
    }
    val creditText = if (credit) creditCardText(errorText) else localizedCreditExhaustedError(errorText)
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
    ).also { origins[it.id] = message.id }
}

internal fun DevEcoHttpApi.SessionMessageTime.hasVisibleUserParts(): Boolean = role == "user" && parts.any { part ->
    (part.type == "text" || part.type == "file") &&
        !part.data.bool("synthetic") &&
        !part.data.bool("ignored")
}

private fun DevEcoHttpApi.SessionPart.devecoResourceUri(): String? = data.obj("metadata")?.obj("deveco")?.str("uri")

private fun DevEcoHttpApi.SessionPart.toDevecoResourceAttachment(): PromptPart.Resource.Text? {
    if (type != "text" || data.bool("synthetic") || data.bool("ignored")) return null
    val uri = devecoResourceUri() ?: return null
    val text = data.str("text")?.takeIf { it.isNotEmpty() } ?: return null
    return PromptPart.Resource.Text(uri = uri, text = text, name = devecoContextUriTitle(uri))
}

/**
 * Reinserts local-only rows at the position they occupied before a snapshot replaced
 * the server-backed portion of the transcript.
 */
internal fun mergeSnapshotItems(
    rendered: List<ConversationItem>,
    previousItems: List<ConversationItem>,
    localItems: List<ConversationItem>,
): List<ConversationItem> {
    val renderedTurn = userTurnOrdinals(rendered)
    val creditTurns = rendered.indices
        .filter { isCreditExhaustionSurface(rendered[it]) }
        .map { renderedTurn[it] }
        .toSet()
    val previousTurn = userTurnOrdinals(previousItems)
    val previousTurnById = previousItems
        .mapIndexed { index, item -> item.id to previousTurn[index] }
        .toMap()
    val remainingLocalItems = localItems.filterNot { item ->
        val turn = previousTurnById[item.id] ?: return@filterNot false
        if (turn !in creditTurns) return@filterNot false
        item.id.startsWith(PROVISIONAL_ERROR_ID_PREFIX) ||
            (
                item is ConversationItem.Assistant.Text &&
                    item.text.isBlank() &&
                    item.errorText != null
                )
    }
    if (remainingLocalItems.isEmpty()) return rendered
    val originalIndexById = previousItems.mapIndexed { index, item -> item.id to index }.toMap()
    val merged = rendered.toMutableList()
    remainingLocalItems
        .filter { item -> merged.none { it.id == item.id } }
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

private fun userTurnOrdinals(items: List<ConversationItem>): List<Int> {
    var ordinal = -1
    return items.map { item ->
        if (item is ConversationItem.User && !item.internalOnly) ordinal++
        ordinal
    }
}

/**
 * Plans a durable snapshot application against the current transcript. This is model state
 * projection only; fetching and scheduling belong to ConversationLoader, and the projected
 * plan is committed through the session update queue.
 */
internal fun planSessionSnapshot(
    snapshot: List<DevEcoHttpApi.SessionMessageTime>,
    previousItems: List<ConversationItem>,
    originalTexts: Map<Int, String> = emptyMap(),
    fileReferences: Map<Int, List<FileReference>> = emptyMap(),
    attachments: Map<Int, List<PromptPart>> = emptyMap(),
    restoreTypedText: (String) -> String? = { null },
    previousOrigins: Map<String, String> = emptyMap(),
): SnapshotPlan {
    val currentVisibleUsers = previousItems.filterIsInstance<ConversationItem.User>()
        .filterNot { it.internalOnly }
    val currentInternalUsers = previousItems.filterIsInstance<ConversationItem.User>()
        .filter { it.internalOnly }
    val serverVisibleUserIds = snapshot
        .filter { it.hasVisibleUserParts() }
        .map { it.id }
        .toSet()
    val serverInternalUserIds = snapshot
        .filter { it.role == "user" && !it.hasVisibleUserParts() }
        .map { it.id }
        .toSet()
    val projection = renderSessionSnapshotWithOrigins(
        snapshot = snapshot,
        localUsers = currentVisibleUsers,
        originalTexts = originalTexts,
        fileReferences = fileReferences,
        attachments = attachments,
        restoreTypedText = restoreTypedText,
        previousItems = previousItems,
        localOrigins = previousOrigins,
    )
    val canonical = projection.items
    val canonicalIds = canonical.mapTo(mutableSetOf()) { it.id }
    val canonicalErrorSources = canonicalErrorSources(canonical, projection.origins)
    // A local row whose durable source is already projected must not be kept
    // as an extra: it would render the same prompt twice under two ids.
    val localExtras = currentVisibleUsers.filter { user ->
        val source = previousOrigins[user.id]
        source == null || source !in serverVisibleUserIds
    } +
        currentInternalUsers.filter { user ->
            val source = previousOrigins[user.id]
            source == null || source !in serverInternalUserIds
        } +
        previousItems.filterIsInstance<ToolItem>().filter { it.id !in canonicalIds && !isTodoTool(it) } +
        snapshotLocalSystemRows(previousItems) +
        snapshotLocalTerminalErrors(previousItems).filterNot { error ->
            val errorIndex = previousItems.indexOfFirst { it.id == error.id }
            val user = previousItems.take(errorIndex)
                .lastOrNull { it is ConversationItem.User && !it.internalOnly } as? ConversationItem.User
            val source = user?.let {
                previousOrigins[it.id] ?: projection.origins[it.id] ?: it.id.removePrefix("USER-")
            }
            source != null && source in canonicalErrorSources
        }
    return SnapshotPlan(
        canonical = canonical,
        merged = mergeSnapshotItems(canonical, previousItems, localExtras),
        origins = projection.origins,
    )
}

private fun renderToolPart(
    part: DevEcoHttpApi.SessionPart,
    previousById: Map<String, ConversationItem>,
    sourceMessageId: String,
    origins: MutableMap<String, String>,
): ConversationItem? {
    val callID = part.data.str("callID") ?: return null
    val toolName = part.data.str("tool").orEmpty()
    val state = part.data.obj("state") ?: return null
    val incomingStatus = when (state.str("status")) {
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
    // A stale snapshot can still report pending/running after the live stream
    // finished the call; tool status only moves forward within one call.
    val previousTool = previous as? ConversationItem.Assistant.ToolItem
    if (previousTool != null && toolStatusRank(previousTool.native.status) > toolStatusRank(incomingStatus)) {
        origins[previousTool.id] = sourceMessageId
        return previousTool
    }
    // Error/abort states drop the persisted title along with metadata; keep
    // whatever the live item already showed instead of regressing to the bare
    // tool name ("task") on the live-to-snapshot handover after a stop. Across
    // restarts there is no live item, but the task input survives error states
    // and its description is the title's original source.
    val title = state.str("title")
        ?: (previous as? ToolItem)?.native?.title?.takeIf {
            it.isNotBlank() && !it.equals(toolName, ignoreCase = true)
        }
        ?: state.obj("input")?.str("description")?.takeIf { it.isNotBlank() }
        ?: toolName.takeIf { it.isNotBlank() }
        ?: MyMessageBundle.message("session.tool.call")
    val path = AcpToolInputParser.readOutputPath(state)
        ?: AcpToolInputParser.readPath(input)
        ?: previous?.toolCall()?.let(::previousToolPath)
    val native = com.agentclientprotocol.model.SessionUpdate.ToolCall(
        toolCallId = com.agentclientprotocol.model.ToolCallId(callID),
        title = title,
        status = incomingStatus,
        content = listOf(
            com.agentclientprotocol.model.ToolCallContent.Content(
                com.agentclientprotocol.model.ContentBlock.Text(output),
            ),
        ),
        locations = listOfNotNull(path?.let { com.agentclientprotocol.model.ToolCallLocation(path = it) }),
        rawInput = input,
        rawOutput = state,
        _meta = toolName.takeIf { it.isNotBlank() }?.let {
            JsonObject(mapOf("toolName" to JsonPrimitive(it)))
        },
    )
    return toolItemFrom(
        native = native,
        createdAt = state.long("time", "start") ?: 0L,
        completedAt = state.long("time", "end") ?: 0L,
        backgroundMerged = (previous as? ConversationItem.Assistant.ToolItem)?.backgroundMerged == true,
    ).let { item ->
        if (item is ConversationItem.Assistant.ToolItem.FileMutation) {
            item.apply {
                setFileEdits(
                    (previous as? ConversationItem.Assistant.ToolItem.FileMutation)?.fileEdits.orEmpty(),
                )
            }
        } else {
            item
        }
    }.also { origins[it.id] = sourceMessageId }
}

private fun toolStatusRank(status: ToolCallStatus?): Int = when (status) {
    ToolCallStatus.PENDING -> 0
    ToolCallStatus.IN_PROGRESS -> 1
    ToolCallStatus.COMPLETED, ToolCallStatus.FAILED -> 2
    null -> -1
}

private fun previousToolPath(tool: ToolItem): String? = AcpToolInputParser.readOutputPath(tool.rawOutput())
    ?: tool.locations().firstOrNull()?.path?.takeIf { it.isNotBlank() }
    ?: AcpToolInputParser.readPath(tool.rawInput())

private fun renderSystemSnapshot(
    message: DevEcoHttpApi.SessionMessageTime,
    origins: MutableMap<String, String>,
): List<ConversationItem> {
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
            ).also { origins[it.id] = message.id },
        )
    }
}

private fun renderSystemParts(
    parts: List<DevEcoHttpApi.SessionPart>,
    sourceMessageId: String?,
    messageCreatedAt: Long,
    origins: MutableMap<String, String>,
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
            role = org.deveco.code.session.model.conversation.SystemRole.COMPACTION_DIVIDER,
            createdAt = part.data.long("time", "created") ?: messageCreatedAt,
            completedAt = part.data.long("time", "completed") ?: 0L,
        ).also { item -> sourceMessageId?.let { id -> origins[item.id] = id } }

        "retry" -> {
            val message = part.data.obj("error")?.str("message") ?: return@mapNotNull null
            ConversationItem.system(
                id = "$SNAPSHOT_SYSTEM_ID_PREFIX${part.id}",
                title = MyMessageBundle.message("session.retry.title"),
                text = message,
                createdAt = part.data.long("time", "created") ?: 0L,
            ).also { item -> sourceMessageId?.let { id -> origins[item.id] = id } }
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

/**
 * Keeps a terminal error card that the live stream rendered but the durable
 * snapshot has not recorded yet. Without this, a snapshot that was already in
 * flight when the stream failed replaces the transcript and drops the card.
 * The id check in [mergeSnapshotItems] keeps the card single if a later
 * snapshot does persist it under the same id.
 */
internal fun snapshotLocalTerminalErrors(messages: List<ConversationItem>): List<ConversationItem> = messages.filter {
    it is ConversationItem.Assistant.Text &&
        it.state is org.deveco.code.session.model.conversation.AssistantContentState.Failed
}

private fun canonicalErrorSources(items: List<ConversationItem>, origins: Map<String, String>): Set<String> {
    val sources = mutableSetOf<String>()
    var currentUserSource: String? = null
    items.forEach { item ->
        when (item) {
            is ConversationItem.User -> {
                currentUserSource = origins[item.id] ?: item.id.removePrefix("USER-")
            }

            is ConversationItem.Assistant.Text -> {
                val source = currentUserSource
                if (source != null && item.errorText != null) sources += source
            }

            is ConversationItem.System -> {
                val source = currentUserSource
                if (source != null && isCreditExhaustedItem(item)) sources += source
            }

            else -> Unit
        }
    }
    return sources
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
