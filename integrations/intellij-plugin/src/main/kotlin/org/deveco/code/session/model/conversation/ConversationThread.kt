/*
 * Conversation model design
 * -------------------------
 * ConversationThread is one independent conversation (main or subagent) and the only stateful
 * holder for that conversation. Activities have stable identity; item content is stateful one
 * level below them, so streaming and tool output updates do not replace the activity hierarchy.
 * ACP remains the live transport. Protocol adapters map ACP terminal reasons into domain
 * ActivityResult values, and protocol-specific values must not leak into these model types.
 */

package org.deveco.code.session.model.conversation

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallStatus
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.PROVISIONAL_ERROR_ID_PREFIX
import org.deveco.code.session.model.command.slashCommandName
import org.deveco.code.session.model.configuration.SessionConfiguration
import org.deveco.code.session.model.hasVisibleUserParts
import org.deveco.code.session.model.interaction.PermissionInteraction
import org.deveco.code.session.model.interaction.QuestionInteraction
import org.deveco.code.session.model.isCreditExhaustedItem
import org.deveco.code.session.model.isCreditExhaustionSurface
import org.deveco.code.session.model.isCreditFailureType
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.toFileReferences
import org.deveco.code.session.replay.afterCanonicalResult
import org.deveco.code.session.replay.agentIdsMissingServerTimes
import org.deveco.code.session.replay.borrowedUserCreatedAt
import org.deveco.code.session.replay.canonicalActivityResult
import org.deveco.code.session.replay.lastCompleteAgentToMove
import org.deveco.code.session.replay.latestAssistantMessage
import org.deveco.code.session.replay.mayBeRefinedBy
import org.deveco.code.session.replay.parentIdsByLocalItem
import org.deveco.code.session.replay.terminalAssistantMessage
import org.deveco.code.session.replay.visibleServerUserMessages
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.session.usage.TokenUsage
import java.util.concurrent.atomic.AtomicInteger

@Stable
internal class ConversationThread(
    val id: String,
    configuration: SessionConfiguration,
    val parentThreadId: String? = null,
) {
    constructor(id: String, parentThreadId: String? = null) : this(
        id = id,
        configuration = SessionConfiguration(),
        parentThreadId = parentThreadId,
    )

    val activities: SnapshotStateList<ConversationActivity> = mutableStateListOf()
    val pendingPrompts: SnapshotStateList<ConversationInput> = mutableStateListOf()
    val permissionInteractions: SnapshotStateMap<String, PermissionInteraction> = mutableStateMapOf()
    val questionInteractions: SnapshotStateMap<String, QuestionInteraction> = mutableStateMapOf()
    val subagents: SnapshotStateMap<String, SubagentLink> = mutableStateMapOf()

    // Parent-side subagent bookkeeping, observed from the ACP stream and the
    // child-session reconcile. Keyed by THINK-card item id so replayed cards
    // whose tool part lost metadata still resolve their child and model rows.
    val subagentChildren: SnapshotStateMap<String, String> = mutableStateMapOf()
    val subagentStartedAtById: SnapshotStateMap<String, Long> = mutableStateMapOf()
    val subagentModels: SnapshotStateMap<String, Pair<String, String>> = mutableStateMapOf()

    // Terminal failures of loaded child transcripts, keyed by child session.
    // Durable across snapshot rebuilds: the error tail can load while the card
    // still runs, and a rebuild may re-land the card as COMPLETED, so the
    // display derivation re-applies from this record, not a one-shot fold.
    val subagentOutcomes: SnapshotStateMap<String, Boolean> = mutableStateMapOf()
    val tokenUsage = TokenUsage(configuration)

    var sendTick by mutableIntStateOf(0)
        private set

    var activeActivityId: String? by mutableStateOf(null)
        private set

    private val itemLocations = mutableMapOf<String, MessageLocation>()
    private val itemOrigins = mutableStateMapOf<String, String>()

    @Volatile
    internal var terminalErrorHandled = false

    var activeTurnId: String? by mutableStateOf(null)
        private set

    @Volatile
    private var lastTurnId: String? = null

    @Volatile
    var stopRequested: Boolean = false
        private set

    @Volatile
    var isStopped: Boolean = false
        private set

    val isPrompting: Boolean get() = activeTurnId != null

    fun items(): List<ConversationItem> = activities.flatMap { it.items.toList() }

    internal data class CreditExhaustionNotice(val message: String?)

    /**
     * The newest visible user turn's credit-exhaustion message, or null when
     * that turn ended normally. The composer-top notice uses this instead of
     * scanning the whole thread so an old exhausted turn does not keep the
     * banner after a newer turn starts.
     */
    fun latestTurnCreditExhaustionNotice(): CreditExhaustionNotice? {
        val messages = items()
        val lastUserIndex = messages.indexOfLast { it is ConversationItem.User && !it.internalOnly }
        val turnItems = if (lastUserIndex >= 0) {
            messages.subList(lastUserIndex + 1, messages.size)
        } else {
            messages
        }
        val exhausted = turnItems.filter(::isCreditExhaustionSurface)
        if (exhausted.isEmpty()) return null
        val message = exhausted.asReversed().firstNotNullOfOrNull { item ->
            when (item) {
                is ConversationItem.System -> item.text.takeIf { it.isNotBlank() }
                is ConversationItem.Assistant.Text -> item.errorText?.takeIf { it.isNotBlank() }
                else -> null
            }
        }
        return CreditExhaustionNotice(message)
    }

    fun activityForItem(itemId: String): ConversationActivity? = locate(itemId)?.activity

    fun activity(activityId: String): ConversationActivity? = activities.firstOrNull { it.id == activityId }

    fun interactionActivityId(): String? {
        val latest = activities.lastOrNull()?.id
        return if (isPrompting) activeActivityId ?: latest else latest
    }

    fun isFirstUserActivity(activityId: String): Boolean {
        val firstUserActivity = activities.firstOrNull { activity ->
            activity.items.any { it is ConversationItem.User && !it.internalOnly }
        } ?: return false
        return firstUserActivity.id == activityId
    }

    fun visibleUserTurnOrdinal(activityId: String): Int? {
        val userActivities = activities.filter { it.inputs.isNotEmpty() }
        val index = userActivities.indexOfFirst { it.id == activityId }
        return index.takeIf { it >= 0 }
    }

    fun message(itemId: String): ConversationItem? = locate(itemId)?.let { location ->
        location.activity.items.getOrNull(location.itemIndex)
    }

    fun append(
        message: ConversationItem,
        delivery: PromptDelivery? = null,
        sourceMessageId: String? = null,
    ): ConversationItem = inTransaction {
        appendInternal(message, delivery)
        putOrigin(message.id, sourceMessageId)
        message
    }

    fun insertMessage(index: Int, item: ConversationItem): ConversationItem {
        val current = items().toMutableList()
        current.add(index.coerceIn(0, current.size), item)
        restore(current)
        return item
    }

    fun appendUser(
        input: ConversationInput,
        internalOnly: Boolean = false,
        delivery: PromptDelivery? = null,
        sourceMessageId: String? = null,
        pluginCachedDisplayText: String? = null,
    ): ConversationItem.User = append(
        ConversationItem.user(
            input = input,
            internalOnly = internalOnly,
            pluginCachedDisplayText = pluginCachedDisplayText,
        ),
        delivery,
        sourceMessageId,
    ) as ConversationItem.User

    fun appendSystemMessage(
        title: String,
        text: String,
        internalOnly: Boolean = false,
        idPrefix: String? = null,
        sourceMessageId: String? = null,
        creditExhausted: Boolean = false,
    ): ConversationItem.System {
        val itemId = "${idPrefix ?: "SYSTEM-"}${System.nanoTime()}"
        val item = ConversationItem.system(
            id = itemId,
            title = title,
            text = text,
            internalOnly = internalOnly,
            creditExhausted = creditExhausted,
        )
        append(item, sourceMessageId = sourceMessageId)
        return item
    }

    fun appendPromptUser(prompt: Prompt, id: String = "USER-${System.nanoTime()}"): ConversationItem.User = appendUser(
        ConversationInput.fromPrompt(
            id = id,
            prompt = prompt,
            createdAt = System.currentTimeMillis(),
        ),
    )

    fun appendSystemNotice(text: String, idPrefix: String = "SYS-"): ConversationItem.System = appendSystemMessage(
        title = MyMessageBundle.message("session.message.system"),
        text = text,
        idPrefix = idPrefix,
    )

    /**
     * Fallback projection for a terminal error whose assistant message is durable
     * on the server but owned by no live activity. The placeholder carries the
     * server message id, so a later durable snapshot that projects the same
     * failure deduplicates it away (mergeSnapshotItems id check) instead of
     * duplicating the card, while a snapshot that never arrives (failed or empty
     * read) still leaves the failure visible.
     */
    fun appendOrphanTerminalError(messageId: String, errorText: String): ConversationItem.Assistant.Text? =
        inTransaction {
            if (message(messageId) != null) return@inTransaction null
            append(
                ConversationItem.agent(
                    id = messageId,
                    text = "",
                    state = AssistantContentState.Failed(errorText),
                ),
            ) as ConversationItem.Assistant.Text
        }

    fun appendRejectedPrompt(prompt: Prompt, advice: String) {
        appendPromptUser(prompt)
        appendSystemNotice(advice)
    }

    fun appendTurnBoundary(
        id: String = "TURN-${System.nanoTime()}",
        createdAt: Long = System.currentTimeMillis(),
    ): ConversationItem.System = append(newTurnBoundary(id, createdAt)) as ConversationItem.System

    fun appendCompactionDivider(
        id: String = "TURN-COMPACT-${System.nanoTime()}",
        createdAt: Long = System.currentTimeMillis(),
    ): ConversationItem.System = append(
        ConversationItem.system(
            id = id,
            title = "",
            text = "",
            role = SystemRole.COMPACTION_DIVIDER,
            createdAt = createdAt,
        ),
    ) as ConversationItem.System

    fun upsertUser(
        input: ConversationInput,
        internalOnly: Boolean = false,
        sourceMessageId: String? = null,
        pluginCachedDisplayText: String? = null,
    ): ConversationItem.User = inTransaction {
        // One session's transcript is small and this only runs while replaying
        // user chunks; the linear scan avoids a parallel index that would have
        // to stay in sync with restore/remove/replace.
        val existingBySource = sourceMessageId
            ?.takeIf { it.isNotBlank() }
            ?.let { source ->
                items().firstOrNull {
                    it is ConversationItem.User && this.sourceMessageId(it.id) == source
                } as? ConversationItem.User
            }
        val existing = existingBySource ?: message(input.id) as? ConversationItem.User
        if (existing != null) {
            // Keep the row identity and original creation time so a replayed
            // duplicate cannot move the prompt to a later position.
            val replacement = ConversationItem.user(
                input = if (existingBySource != null) {
                    input.copy(id = existing.id, createdAt = existing.createdAt)
                } else {
                    input
                },
                internalOnly = internalOnly,
                pluginCachedDisplayText = pluginCachedDisplayText
                    ?: existing.pluginCachedDisplayText
                    ?: keptSlashInvocation(existing, input),
            )
            replaceMessageAt(existing.id, replacement)
            sourceMessageId?.let { putOrigin(replacement.id, it) }
            return@inTransaction replacement
        }
        val user = ConversationItem.user(
            input = input,
            internalOnly = internalOnly,
            pluginCachedDisplayText = pluginCachedDisplayText,
        )
        appendInternal(user)
        sourceMessageId?.let { putOrigin(user.id, it) }
        user
    }

    fun removeTurnAnchor(activityId: String): Boolean = inTransaction {
        val anchorId = activity(activityId)?.userAnchorId ?: return@inTransaction false
        removeMessage(anchorId) != null
    }

    /**
     * The server persists subagent/command turns as their expanded text, so an
     * echo can replace a locally authored "/name args" prompt with plain args.
     * Keep the authored invocation for display when the echo is exactly its
     * argument text; sending is unaffected.
     */
    private fun keptSlashInvocation(existing: ConversationItem.User, incoming: ConversationInput): String? {
        val typed = existing.text
        val name = slashCommandName(typed) ?: return null
        val body = typed.trimStart().removePrefix("/").removePrefix(name).trim()
        if (body.isEmpty() || incoming.prompt.text.trim() != body) return null
        return typed
    }

    fun queueInput(input: ConversationInput) {
        inTransaction {
            pendingPrompts.removeAll { it.id == input.id }
            pendingPrompts += input
        }
    }

    fun removePendingInput(inputId: String): ConversationInput? = inTransaction {
        val index = pendingPrompts.indexOfFirst { it.id == inputId }
        if (index < 0) null else pendingPrompts.removeAt(index)
    }

    fun promoteQueuedInput(inputId: String, message: ConversationItem.User): Boolean = inTransaction {
        val index = pendingPrompts.indexOfFirst { it.id == inputId }
        if (index < 0) return@inTransaction false
        val input = pendingPrompts.removeAt(index)
        appendInternal(message, input.delivery)
        true
    }

    fun replaceMessage(message: ConversationItem): ConversationItem = inTransaction {
        val origin = itemOrigins[message.id]
        val location = locate(message.id)
        if (location == null) {
            appendInternal(message)
        } else {
            location.activity.replaceItem(location.itemIndex, message)
            itemLocations[message.id] = location
        }
        putOrigin(message.id, origin)
        message
    }

    fun replaceMessageAt(itemId: String, replacement: ConversationItem): ConversationItem? = inTransaction {
        val location = locate(itemId) ?: return@inTransaction null
        val origin = itemOrigins[itemId]
        location.activity.replaceItem(location.itemIndex, replacement)
        itemLocations.remove(itemId)
        itemLocations[replacement.id] = location
        itemOrigins.remove(itemId)
        putOrigin(replacement.id, origin)
        replacement
    }

    fun mutateMessage(itemId: String, mutation: (ConversationItem) -> Unit): Boolean = inTransaction {
        val location = locate(itemId) ?: return@inTransaction false
        mutation(location.activity.items[location.itemIndex])
        location.activity.itemMutated(location.itemIndex)
        true
    }

    fun reduceToolUpdate(itemId: String, update: SessionUpdate.ToolCallUpdate): ConversationItem? = inTransaction {
        val location = locate(itemId) ?: return@inTransaction null
        val current = location.activity.items[location.itemIndex]
        val reduced = current.reduceToolUpdate(update)
        location.activity.replaceItem(location.itemIndex, reduced)
        reduced
    }

    fun mergeToolSnapshot(
        itemId: String,
        replacement: ConversationItem.Assistant.ToolItem,
        backgroundMerged: Boolean = replacement.backgroundMerged,
    ): ConversationItem.Assistant.ToolItem? = inTransaction {
        val location = locate(itemId) ?: return@inTransaction null
        val current = location.activity.items[location.itemIndex].toolCall() ?: return@inTransaction null
        val merged = mergeConversationToolItem(current, replacement, backgroundMerged)
        location.activity.replaceItem(location.itemIndex, merged)
        merged
    }

    fun setFileEdits(itemId: String, edits: List<ToolEditTracker.FileEdit>) {
        inTransaction {
            (message(itemId) as? ConversationItem.Assistant.ToolItem.FileMutation)?.setFileEdits(edits)
        }
    }

    fun removeMessage(itemId: String): ConversationItem? = inTransaction {
        val location = locate(itemId) ?: return@inTransaction null
        val activity = location.activity
        val removed = activity.removeItemAt(location.itemIndex)
        itemLocations.remove(itemId)
        itemOrigins.remove(itemId)
        reindex(activity)
        if (activity.items.isEmpty()) {
            val activityIndex = activities.indexOfFirst { it === activity }
            activities.removeAt(activityIndex)
            if (activeActivityId == activity.id) {
                activeActivityId = activities.lastOrNull()?.id
            }
        }
        removed
    }

    fun moveMessageToEnd(itemId: String): Boolean = inTransaction {
        val location = locate(itemId) ?: return@inTransaction false
        location.activity.moveItemToEnd(location.itemIndex)
        reindex(location.activity)
        true
    }

    fun admitTurn(
        input: ConversationInput,
        ready: Boolean,
        memoryLimitReached: Boolean,
        internalOnly: Boolean = false,
    ): TurnAdmissionResult = synchronized(turnAdmissionLock) {
        inTransaction {
            if (!ready) {
                return@inTransaction TurnAdmissionResult.Rejected(TurnRejectionReason.SESSION_NOT_READY)
            }
            if (memoryLimitReached) {
                return@inTransaction TurnAdmissionResult.Rejected(TurnRejectionReason.CONTEXT_LIMIT_REACHED)
            }
            if (activeTurnId != null) {
                return@inTransaction TurnAdmissionResult.Rejected(TurnRejectionReason.TURN_IN_PROGRESS)
            }

            finishThought()
            appendInternal(ConversationItem.user(input, internalOnly), forceNewActivity = true)
            val activityId = activeActivityId ?: error("Admitted turn has no activity")
            activeTurnId = activityId
            sendTick++
            lastTurnId = activityId
            stopRequested = false
            isStopped = false
            terminalErrorHandled = false
            TurnAdmissionResult.Accepted(
                activityId = activityId,
                visibleUserTurnOrdinal = visibleUserTurnOrdinal(activityId),
            )
        }
    }

    fun beginTurn(activityId: String) {
        inTransaction {
            activeTurnId = activityId
            lastTurnId = activityId
            sendTick++
            stopRequested = false
            isStopped = false
            terminalErrorHandled = false
        }
    }

    fun retargetTurn(activityId: String) {
        inTransaction {
            activeTurnId = activityId
            lastTurnId = activityId
        }
    }

    fun isCurrentTurn(activityId: String): Boolean = activeTurnId == activityId

    fun isCurrentTurnRecovery(activityId: String): Boolean = lastTurnId == activityId

    fun requestStop(): String? = inTransaction {
        val activityId = activeTurnId ?: return@inTransaction null
        stopRequested = true
        activity(activityId)?.markStopping()
        activityId
    }

    fun releaseStop() {
        inTransaction {
            activeTurnId?.let(::activity)?.releaseStopping()
        }
    }

    /** Marks the current turn cancelled before its settlement action reaches the UI queue. */
    fun markStopped() {
        inTransaction {
            isStopped = true
        }
    }

    fun settleTurn(
        activityId: String,
        result: ActivityResult,
        stopped: Boolean,
        completedAt: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(turnAdmissionLock) {
        inTransaction {
            if (!isCurrentTurn(activityId)) return@inTransaction false
            activity(activityId)?.finish(result, completedAt)
            activeTurnId = null
            stopRequested = false
            isStopped = stopped
            true
        }
    }

    fun resetTurnState() {
        activeTurnId = null
        lastTurnId = null
        stopRequested = false
        isStopped = false
        terminalErrorHandled = false
    }

    fun invalidateTurn() {
        activeTurnId = null
        lastTurnId = null
        stopRequested = false
    }

    fun appendAgentChunk(
        id: String,
        chunk: String,
        replayComplete: Boolean,
        isPrompting: Boolean,
        isLoading: Boolean,
    ): Boolean = inTransaction {
        val existing = message(id)
        if (existing == null) {
            if (replayComplete && !isPrompting) {
                val last = items().lastOrNull()
                if (last is ConversationItem.Assistant.Text &&
                    last.text.isEmpty() &&
                    last.errorText == null
                ) {
                    replaceMessageAt(
                        last.id,
                        ConversationItem.agent(
                            id = id,
                            text = chunk,
                            state = if (last.interrupted) {
                                AssistantContentState.Interrupted()
                            } else {
                                AssistantContentState.Completed
                            },
                            createdAt = last.createdAt,
                            completedAt = last.completedAt,
                        ),
                    )
                    return@inTransaction true
                }
                appendInternal(ConversationItem.agent(id = id, text = chunk, state = AssistantContentState.Completed))
                return@inTransaction true
            }
            val lastAgent = items()
                .lastOrNull { it is ConversationItem.Assistant.Text } as? ConversationItem.Assistant.Text
            if (lastAgent?.isComplete == true && !isPrompting && !isLoading) {
                return@inTransaction false
            }
            appendInternal(ConversationItem.agent(id = id, text = chunk, state = AssistantContentState.Streaming))
            return@inTransaction true
        }
        if (existing is ConversationItem.Assistant.Text &&
            existing.isComplete &&
            !replayComplete &&
            !isLoading
        ) {
            return@inTransaction false
        }
        if (existing !is ConversationItem.Assistant.Text) return@inTransaction false
        mutateMessage(existing.id) { (it as ConversationItem.Assistant.Text).appendText(chunk) }
        true
    }

    fun appendThoughtChunk(messageId: String?, chunk: String): ConversationItem.Assistant.Thought = inTransaction {
        val id = messageId?.let { "thought-$it" }
            ?: items().lastOrNull {
                it is ConversationItem.Assistant.Thought &&
                    it.state is AssistantContentState.Streaming
            }?.id
            ?: "thought-${System.nanoTime()}"
        val existing = message(id)
        if (existing is ConversationItem.Assistant.Thought) {
            mutateMessage(id) {
                (it as ConversationItem.Assistant.Thought).apply {
                    appendText(chunk)
                    setState(AssistantContentState.Streaming)
                }
            }
            return@inTransaction existing
        }
        val thought = ConversationItem.thought(id, chunk)
        appendInternal(thought)
        thought
    }

    fun finishThought(
        state: AssistantContentState = AssistantContentState.Completed,
    ): ConversationItem.Assistant.Thought? = inTransaction {
        val thought = items().lastOrNull {
            it is ConversationItem.Assistant.Thought &&
                it.state is AssistantContentState.Streaming
        } as? ConversationItem.Assistant.Thought ?: return@inTransaction null
        mutateMessage(thought.id) {
            (it as ConversationItem.Assistant.Thought).apply {
                setState(state)
            }
        }
        thought
    }

    fun completeLastAgentMessage(durationMs: Long = 0, appendPlaceholder: Boolean = true): Boolean = inTransaction {
        finishThought()
        val agent = items().lastOrNull {
            it is ConversationItem.Assistant.Text && !it.isComplete
        } as? ConversationItem.Assistant.Text
        if (agent != null) {
            mutateMessage(agent.id) {
                (it as ConversationItem.Assistant.Text).apply {
                    setState(AssistantContentState.Completed)
                    updateCompletedAt(System.currentTimeMillis())
                }
            }
            moveMessageToEnd(agent.id)
            return@inTransaction true
        }
        if (!appendPlaceholder) return@inTransaction false
        if (items().none { it is ConversationItem.Assistant.Thought }) return@inTransaction false
        val now = System.currentTimeMillis()
        append(
            ConversationItem.agent(
                id = "AGENT-${System.nanoTime()}",
                text = "",
                state = AssistantContentState.Completed,
                createdAt = now - durationMs,
                completedAt = now,
            ),
        )
        true
    }

    fun markLastAgentInterrupted(notBeforeMs: Long = 0): ConversationItem.Assistant.Text? {
        if (terminalErrorHandled) return null
        return inTransaction {
            finishThought(AssistantContentState.Interrupted())
            val items = items()
            val agent = items.lastOrNull {
                it is ConversationItem.Assistant.Text && !it.isComplete &&
                    (notBeforeMs <= 0 || it.createdAt >= notBeforeMs)
            } as? ConversationItem.Assistant.Text
            if (agent != null) {
                mutateMessage(agent.id) {
                    (it as ConversationItem.Assistant.Text).apply {
                        setState(AssistantContentState.Interrupted(this.errorText))
                        updateCompletedAt(System.currentTimeMillis())
                    }
                }
                moveMessageToEnd(agent.id)
                return@inTransaction agent
            }
            if (items.any {
                    it is ConversationItem.Assistant.Text && it.interrupted && it.createdAt >= notBeforeMs
                }
            ) {
                return@inTransaction null
            }
            val anchor = if (notBeforeMs > 0) {
                items.indexOfLast {
                    it is ConversationItem.User && it.createdAt >= notBeforeMs
                } + 1
            } else {
                items.size
            }
            val at = if (anchor in 1..items.size) anchor else items.size
            val placeholder = ConversationItem.agent(
                id = "AGENT-${System.nanoTime()}",
                text = "",
                state = AssistantContentState.Interrupted(),
            )
            insertMessage(at, placeholder)
            placeholder
        }
    }

    fun markLastAgentWithError(
        errorText: String,
        appendPlaceholder: Boolean = false,
        preserveInterrupted: Boolean = false,
        errorType: String? = null,
    ): ConversationItem.Assistant.Text? {
        terminalErrorHandled = true
        return inTransaction {
            finishThought(AssistantContentState.Failed(errorText))
            val agent = items().lastOrNull {
                it is ConversationItem.Assistant.Text && !it.isComplete
            } as? ConversationItem.Assistant.Text
            if (agent != null) {
                mutateMessage(agent.id) {
                    (it as ConversationItem.Assistant.Text).apply {
                        setState(
                            if (preserveInterrupted && interrupted) {
                                AssistantContentState.Interrupted(errorText)
                            } else {
                                AssistantContentState.Failed(errorText)
                            },
                        )
                        setCreditExhausted(isCreditFailureType(errorType))
                        updateCompletedAt(System.currentTimeMillis())
                    }
                }
                moveMessageToEnd(agent.id)
                return@inTransaction agent
            }
            if (!appendPlaceholder) return@inTransaction null
            val placeholder = ConversationItem.agent(
                id = "AGENT-${System.nanoTime()}",
                text = "",
                state = AssistantContentState.Failed(errorText),
                creditExhausted = isCreditFailureType(errorType),
            )
            append(placeholder)
            placeholder
        }
    }

    /**
     * Renders one credit-exhaustion card for the current turn. A turn that
     * already produced text keeps the card in that answer's footer; a
     * zero-output turn gets the standalone card. Any empty generic failure
     * placeholder left by an earlier settlement path is removed so the card is
     * the only terminal surface.
     */
    fun showCreditExhaustedForTurn(
        activityId: String?,
        errorText: String,
        cloudMessage: String? = errorText,
    ): ConversationItem? = inTransaction {
        // The HTTP read-back can finish after the composer already started the
        // next turn. A late card must never edit that new turn.
        if (activityId != null && activeActivityId != activityId) return@inTransaction null
        terminalErrorHandled = true
        finishThought(AssistantContentState.Failed(errorText))
        val allItems = items()
        val turnItems = activityId?.let(::activity)?.items?.toList()
            ?: activeActivityId?.let(::activity)?.items?.toList()
            ?: allItems.drop(allItems.indexOfLast { it is ConversationItem.User && !it.internalOnly } + 1)

        fun removeBlankAssistantPlaceholders(keepId: String? = null) {
            turnItems
                .filterIsInstance<ConversationItem.Assistant.Text>()
                .filter { it.id != keepId && it.text.isBlank() }
                .forEach { removeMessage(it.id) }
        }

        fun removeProvisionalSystemRows(keepCreditCard: ConversationItem.System? = null) {
            turnItems
                .filterIsInstance<ConversationItem.System>()
                .filter { it.id.startsWith(PROVISIONAL_ERROR_ID_PREFIX) && it.id != keepCreditCard?.id }
                .forEach { removeMessage(it.id) }
        }

        val agent = turnItems.asReversed()
            .filterIsInstance<ConversationItem.Assistant.Text>()
            .firstOrNull { it.text.isNotBlank() }
        if (agent != null) {
            mutateMessage(agent.id) {
                (it as ConversationItem.Assistant.Text).apply {
                    setState(AssistantContentState.Failed(errorText))
                    setCreditExhausted(true)
                    updateCompletedAt(System.currentTimeMillis())
                }
            }
            removeBlankAssistantPlaceholders(keepId = agent.id)
            // The answer footer is the card. Any standalone credit card or
            // generic terminal row left by an earlier settlement/no-response
            // path would duplicate or precede it.
            turnItems
                .filterIsInstance<ConversationItem.System>()
                .filter(::isCreditExhaustedItem)
                .forEach { removeMessage(it.id) }
            removeProvisionalSystemRows()
            moveMessageToEnd(agent.id)
            return@inTransaction agent
        }
        val creditCards = turnItems
            .filterIsInstance<ConversationItem.System>()
            .filter(::isCreditExhaustedItem)
        val existing = creditCards.lastOrNull()
        // A zero-output turn gets exactly one standalone card. Earlier generic
        // terminal rows and any duplicate credit cards are superseded by it.
        if (existing != null) {
            removeBlankAssistantPlaceholders()
            removeProvisionalSystemRows(keepCreditCard = existing)
            creditCards.filter { it.id != existing.id }.forEach { removeMessage(it.id) }
            return@inTransaction existing
        }
        val card = ConversationItem.system(
            id = "${PROVISIONAL_ERROR_ID_PREFIX}${System.nanoTime()}",
            title = MyMessageBundle.message("session.message.system"),
            text = cloudMessage.orEmpty(),
            creditExhausted = true,
        )
        // Append before deleting the last placeholder so removing it cannot
        // empty the activity and redirect the card to an earlier turn.
        append(card)
        removeBlankAssistantPlaceholders()
        removeProvisionalSystemRows(keepCreditCard = card)
        card
    }

    fun turnAgentText(item: ConversationItem): String = collectTurnAgentText(items(), item)

    fun applyToolCall(update: SessionUpdate): ToolChange? = inTransaction {
        val toolCallId = when (update) {
            is SessionUpdate.ToolCall -> update.toolCallId.value
            is SessionUpdate.ToolCallUpdate -> update.toolCallId.value
            else -> error("Expected a tool call update")
        }
        val itemId = "tool-$toolCallId"
        val previous = message(itemId)
        if (previous?.toolCall()?.backgroundMerged == true) return@inTransaction null
        val item = when (update) {
            is SessionUpdate.ToolCall -> ConversationItem.tool(toolItemFrom(update))

            is SessionUpdate.ToolCallUpdate -> previous?.reduceToolUpdate(update)
                ?: ConversationItem.tool(toolItemFrom(update))
        }
        replaceMessage(item)
        val after = item.toolCall() ?: return@inTransaction null
        ToolChange(previous = previous?.toolCall(), current = after)
    }

    /**
     * Child session id of a THINK card from its raw output, the task wrapper
     * text, or the dispatch side table — the fallback that keeps replayed
     * cancelled cards (whose tool part dropped metadata) resolvable.
     */
    internal fun childSessionIdOf(item: ConversationItem): String? {
        val tool = item.toolCall() ?: return null
        return AcpToolInputParser.childSessionId(tool.rawOutput())
            ?: AcpToolInputParser.parseTaskWrapper(item.text)?.id
            ?: subagentChildren[item.id]
    }

    /**
     * Folds a loaded child transcript's outcome into its parent card: a
     * transcript that ends on a durable error refines a completed card to
     * failed, so the main list and the panels agree without reading the child
     * transcript themselves. One-directional by design — terminal errors are
     * durable, and a re-load without one must not resurrect a failed card.
     */
    fun refineSubagentOutcome(childSessionId: String, failed: Boolean) {
        if (!failed) return
        // Recorded before the fold: the error tail can land while the card
        // still runs, and a later rebuild can re-land it as COMPLETED, so the
        // durable record — not this one-shot mutation — carries the failure.
        subagentOutcomes[childSessionId] = true
        inTransaction {
            val card = items().firstOrNull {
                it.toolCall() is ConversationItem.Assistant.ToolItem.Subagent && childSessionIdOf(it) == childSessionId
            } ?: return@inTransaction
            if ((card.toolCall() ?: return@inTransaction).status() != ToolCallStatus.COMPLETED) return@inTransaction
            mutateMessage(card.id) { item ->
                (item as? ConversationItem.Assistant.ToolItem)?.apply {
                    native = native.copy(status = ToolCallStatus.FAILED)
                }
            }
        }
    }

    fun finishActivity(activityId: String, result: ActivityResult, completedAt: Long? = null) {
        inTransaction {
            activities.firstOrNull { it.id == activityId }?.finish(result, completedAt)
        }
    }

    fun applyCanonicalTurnResult(
        activityId: String,
        result: ActivityResult,
        completedAt: Long?,
        serverMessageId: String? = null,
        allowTerminalChange: Boolean = false,
    ): Boolean = inTransaction {
        if (result is ActivityResult.Unknown || result is ActivityResult.Running) return@inTransaction false
        val activity = activities.firstOrNull { it.id == activityId } ?: return@inTransaction false
        // A late canonical read must not rewrite a terminal the transcript
        // already showed; only a full durable rebuild may replace it.
        val shown = (activity.state as? ActivityState.Finished)?.result
        if (!allowTerminalChange && shown != null && !shown.mayBeRefinedBy(result)) {
            return@inTransaction false
        }
        val agent = serverMessageId
            ?.let { id -> activity.items.firstOrNull { it is ConversationItem.Assistant.Text && it.id == id } }
            .let { it as? ConversationItem.Assistant.Text }
            ?: activity.items.asReversed()
                .filterIsInstance<ConversationItem.Assistant.Text>()
                .firstOrNull()
        if (agent != null) {
            agent.setState(agent.state.afterCanonicalResult(result))
            agent.setCreditExhausted(isCreditFailureType((result as? ActivityResult.Failed)?.error?.type))
            if (completedAt != null) agent.updateCompletedAt(completedAt)
        }
        if (result is ActivityResult.Failed) terminalErrorHandled = true
        activity.finish(result, completedAt)
        true
    }

    fun applyReplayMetadata(messages: List<DevEcoHttpApi.SessionMessageTime>): ReplayMetadataResult = inTransaction {
        if (messages.isEmpty()) {
            var completed = 0
            items().forEach { item ->
                if (item is ConversationItem.Assistant.Text && !item.isComplete) {
                    completed++
                    item.setState(AssistantContentState.Completed)
                    item.updateCompletedAt(System.currentTimeMillis())
                }
            }
            return@inTransaction ReplayMetadataResult(completed = completed)
        }

        val subtaskUserIds = messages
            .asSequence()
            .filter { it.role == "user" && it.hasSubtaskPart }
            .map { it.id }
            .toSet()
        if (subtaskUserIds.isNotEmpty()) {
            val subtaskUserCreatedAtById = messages
                .filter { it.id in subtaskUserIds }
                .associate { it.id to it.createdAt }
            restore(
                insertSubtaskTurnBoundaries(
                    items(),
                    parentIdsByLocalItem(messages),
                    subtaskUserIds,
                    subtaskUserCreatedAtById,
                ),
                clearMetadata = true,
            )
        }

        val byId = messages.associateBy { it.id }
        val serverUsers = visibleReplayUsers(messages)
        val missingAgentIds = agentIdsMissingServerTimes(items(), byId.keys)
        var completed = 0
        var userOrdinal = 0
        items().forEach { item ->
            when (item) {
                is ConversationItem.Assistant.Text -> {
                    val server = item.id.takeUnless { it in missingAgentIds }?.let(byId::get)
                    if (server != null) {
                        if (sourceMessageId(item.id) == null) {
                            bindSourceMessageId(item.id, server.id)
                        }
                        item.updateCreatedAt(server.createdAt)
                        item.updateCompletedAt(server.completedAt ?: 0L)
                        if (item.state == AssistantContentState.Streaming) {
                            completed++
                            item.setState(AssistantContentState.Completed)
                        }
                    } else {
                        if (!item.isComplete) {
                            completed++
                            item.setState(AssistantContentState.Completed)
                        }
                        item.updateCompletedAt(System.currentTimeMillis())
                    }
                }

                is ConversationItem.User -> {
                    if (!item.internalOnly && userOrdinal < serverUsers.size) {
                        val serverUser = serverUsers[userOrdinal]
                        if (sourceMessageId(item.id) == null) {
                            bindSourceMessageId(item.id, serverUser.id)
                        }
                        val createdAt = serverUser.createdAt
                        if (createdAt != item.createdAt) {
                            replaceMessageAt(item.id, item.withCreatedAt(createdAt))
                        }
                        userOrdinal++
                    }
                }

                else -> Unit
            }
        }
        ReplayMetadataResult(
            completed = completed,
            localUserCount = items().count { it is ConversationItem.User && !it.internalOnly },
            serverUserCount = serverUsers.size,
            missingAgentIds = missingAgentIds,
        )
    }

    fun finishReplay(messages: List<DevEcoHttpApi.SessionMessageTime>): ReplayFinishResult =
        finishReplay(messages, interruptedUserIndices = emptySet(), userMessageCount = 0)

    fun finishReplay(
        messages: List<DevEcoHttpApi.SessionMessageTime>,
        interruptedUserIndices: Set<Int>,
        userMessageCount: Int,
    ): ReplayFinishResult = inTransaction {
        var completed = 0
        items().forEach { item ->
            if (item is ConversationItem.Assistant.Text && !item.isComplete) {
                completed++
                item.setState(AssistantContentState.Completed)
                item.updateCompletedAt(System.currentTimeMillis())
            }
        }

        if (interruptedUserIndices.isNotEmpty()) {
            var userIndex = -1
            items().forEach { item ->
                when (item) {
                    is ConversationItem.User -> userIndex++

                    is ConversationItem.Assistant.Text -> {
                        if (userIndex in interruptedUserIndices && !item.interrupted) {
                            item.setState(AssistantContentState.Interrupted(item.errorText))
                            item.updateCompletedAt(System.currentTimeMillis())
                        }
                    }

                    else -> Unit
                }
            }
        }

        val finalItem = items().lastOrNull()
        if (finalItem is ConversationItem.User || finalItem is ConversationItem.Assistant.Thought) {
            append(
                ConversationItem.agent(
                    id = "AGENT-${System.nanoTime()}",
                    text = "",
                    state = if (userMessageCount - 1 in interruptedUserIndices) {
                        AssistantContentState.Interrupted()
                    } else {
                        AssistantContentState.Completed
                    },
                ),
            )
        }

        var errors = 0
        if (messages.isNotEmpty()) {
            val serverUsers = visibleReplayUsers(messages)
            val usersById = messages.filter { it.role == "user" }.associateBy { it.id }
            var serverUserOrdinal = 0
            activities.toList().forEach { activity ->
                val explicitUser = serverUsers.firstOrNull { user ->
                    activity.inputs.any { it.id == user.id }
                }
                val boundaryUserId = activity.items
                    .firstOrNull { it is ConversationItem.System && it.turnBoundary }
                    ?.id
                    ?.removePrefix("TURN-")
                    ?.takeIf { it in usersById }
                val ordinalUser = serverUsers.getOrNull(serverUserOrdinal)
                    .takeIf { activity.inputs.isNotEmpty() }
                val serverUserId = explicitUser?.id ?: boundaryUserId ?: ordinalUser?.id
                if (activity.inputs.isNotEmpty()) serverUserOrdinal++

                val latest = latestAssistantMessage(messages, serverUserId)
                val terminal = terminalAssistantMessage(messages, serverUserId)
                val legacy = inferredResult(
                    activity.items.toList(),
                    ActivityResult.Incomplete(IncompleteReason.UNKNOWN),
                )
                val result = when {
                    terminal != null -> canonicalActivityResult(terminal, legacyFallback = legacy)
                    latest != null -> ActivityResult.Incomplete(IncompleteReason.UNKNOWN)
                    else -> canonicalActivityResult(null, legacyFallback = legacy)
                }
                if (result is ActivityResult.Failed) errors++
                val serverMessage = terminal ?: latest
                applyCanonicalTurnResult(
                    activityId = activity.id,
                    result = result,
                    completedAt = serverMessage?.completedAt,
                    serverMessageId = serverMessage?.id,
                    allowTerminalChange = true,
                )
            }
        }

        items().filterIsInstance<ConversationItem.Assistant.Text>()
            .filterNot { it.isComplete }
            .forEach { it.setState(AssistantContentState.Completed) }
        lastCompleteAgentToMove(items())?.let(::moveMessageToEnd)
        finalizeRestoredActivities()
        ReplayFinishResult(completed = completed, errors = errors)
    }

    fun markActiveActivityStopping() {
        inTransaction {
            activities.firstOrNull { it.id == activeActivityId }?.markStopping()
        }
    }

    fun releaseActiveActivityStopping() {
        inTransaction {
            activities.firstOrNull { it.id == activeActivityId }?.releaseStopping()
        }
    }

    fun finalizeRestoredActivities() {
        inTransaction {
            activities.forEach { activity ->
                if (activity.state !is ActivityState.Finished) {
                    activity.finish(
                        inferredResult(activity.items.toList(), ActivityResult.Incomplete(IncompleteReason.UNKNOWN)),
                    )
                }
            }
        }
    }

    private fun visibleReplayUsers(
        messages: List<DevEcoHttpApi.SessionMessageTime>,
    ): List<DevEcoHttpApi.SessionMessageTime> = messages.filter {
        it.role == "user" &&
            it.hasVisibleUserParts() &&
            !it.hasSubtaskPart &&
            !it.hasCompactionPart &&
            !(it.hasDebugStatePart && !it.hasTextPart)
    }

    fun permissionInteraction(id: String): PermissionInteraction? = permissionInteractions[id]

    fun addPermissionInteraction(interaction: PermissionInteraction) {
        permissionInteractions[interaction.id] = interaction
    }

    fun updatePermissionInteraction(
        interactionId: String,
        transform: (PermissionInteraction) -> PermissionInteraction,
    ): PermissionInteraction? {
        val current = permissionInteractions[interactionId] ?: return null
        val updated = transform(current)
        permissionInteractions[interactionId] = updated
        return updated
    }

    fun questionInteraction(id: String): QuestionInteraction? = questionInteractions[id]

    fun addQuestionInteraction(interaction: QuestionInteraction) {
        questionInteractions[interaction.id] = interaction
    }

    fun updateQuestionInteraction(
        interactionId: String,
        transform: (QuestionInteraction) -> QuestionInteraction,
    ): QuestionInteraction? {
        val current = questionInteractions[interactionId] ?: return null
        val updated = transform(current)
        questionInteractions[interactionId] = updated
        return updated
    }

    fun addSubagent(subagent: SubagentLink) {
        subagents[subagent.id] = subagent
    }

    fun restore(
        messages: List<ConversationItem>,
        clearMetadata: Boolean = false,
        origins: Map<String, String>? = null,
    ) {
        val restored = groupActivities(messages)
        val restoredIds = messages.mapTo(mutableSetOf()) { it.id }
        val restoredActivityIds = restored.mapTo(mutableSetOf()) { it.id }
        val nextOrigins = (origins ?: itemOrigins).filterKeys { it in restoredIds }
        inTransaction {
            activities.clear()
            activities.addAll(restored)
            itemOrigins.clear()
            itemOrigins.putAll(nextOrigins)
            rebuildIndexes()
            // A snapshot may land while a turn streams. Dropping the id here would
            // orphan that turn: its ACP completion settles by id and would be
            // rejected, leaving the composer stuck in "responding". Keep the live
            // turn when the rebuild still contains its activity.
            val keepTurn = activeTurnId in restoredActivityIds
            activeActivityId = if (keepTurn) activeTurnId else restored.lastOrNull()?.id
            if (!keepTurn) {
                activeTurnId = null
                lastTurnId = null
            }
            stopRequested = false
            isStopped = false
            if (clearMetadata) {
                pendingPrompts.clear()
                permissionInteractions.clear()
                questionInteractions.clear()
                subagents.clear()
                // The replay rebuild restructures items but keeps their ids:
                // live subagent bookkeeping survives for the items it keeps, so
                // a running card holds its child link, start time, and model
                // row instead of degrading until an async reconcile re-finds
                // only some of them.
                subagentChildren.keys.retainAll(restoredIds)
                subagentStartedAtById.keys.retainAll(restoredIds)
                subagentModels.keys.retainAll(restoredIds)
            }
        }
    }

    fun applySnapshot(
        messages: List<ConversationItem>,
        origins: Map<String, String> = emptyMap(),
        replayMessages: List<DevEcoHttpApi.SessionMessageTime> = emptyList(),
        finalize: Boolean = !isPrompting,
    ): Boolean = synchronized(turnAdmissionLock) {
        inTransaction {
            // A prompt may be admitted on another thread while this snapshot was
            // in flight; that turn owns the transcript and must not be replaced.
            if (isPrompting) return@inTransaction false
            val itemIds = messages.mapTo(mutableSetOf()) { it.id }
            val existingOrigins = itemOrigins.filterKeys { id -> id in itemIds && id !in origins }
            restore(messages, origins = origins + existingOrigins)
            if (finalize && replayMessages.isNotEmpty()) {
                applyReplayMetadata(replayMessages)
                finishReplay(replayMessages)
            }
            true
        }
    }

    fun sourceMessageId(itemId: String): String? = itemOrigins[itemId]

    fun sourceMessageId(item: ConversationItem): String? = itemOrigins[item.id]

    fun sourceOrigins(): Map<String, String> = itemOrigins.toMap()

    fun bindSourceMessageId(itemId: String, sourceMessageId: String?) = inTransaction {
        putOrigin(itemId, sourceMessageId)
    }

    fun clear() {
        inTransaction {
            activities.clear()
            pendingPrompts.clear()
            permissionInteractions.clear()
            questionInteractions.clear()
            subagents.clear()
            subagentChildren.clear()
            subagentStartedAtById.clear()
            subagentModels.clear()
            subagentOutcomes.clear()
            itemLocations.clear()
            itemOrigins.clear()
            activeActivityId = null
            activeTurnId = null
            lastTurnId = null
            stopRequested = false
            isStopped = false
            terminalErrorHandled = false
        }
    }

    private fun appendInternal(
        message: ConversationItem,
        delivery: PromptDelivery? = null,
        forceNewActivity: Boolean = false,
    ) {
        val active = activities.firstOrNull { it.id == activeActivityId }
        val startsActivity = forceNewActivity || when (message) {
            is ConversationItem.User ->
                !message.internalOnly &&
                    delivery != PromptDelivery.STEER &&
                    active?.isTurnBoundaryOnly() != true

            is ConversationItem.System -> message.turnBoundary

            is ConversationItem.Assistant -> false
        }
        val activityId = when {
            startsActivity -> "activity-${message.id}"
            active != null -> active.id
            else -> "activity-${message.id}"
        }
        val activity = activities.firstOrNull { it.id == activityId } ?: ConversationActivity(activityId).also {
            activities += it
        }
        activity.append(
            message = message,
            input = (message as? ConversationItem.User)
                ?.takeUnless { it.internalOnly }
                ?.input
                ?.let { input -> delivery?.let { input.copy(delivery = it) } ?: input },
        )
        activeActivityId = activityId
        itemLocations[message.id] = MessageLocation(activity, activity.items.lastIndex)
    }

    private fun locate(itemId: String): MessageLocation? {
        val location = itemLocations[itemId] ?: return null
        if (location.activity.items.getOrNull(location.itemIndex)?.id == itemId) return location
        return activities.firstNotNullOfOrNull { activity ->
            activity.items.indexOfFirst { it.id == itemId }
                .takeIf { it >= 0 }
                ?.let { index -> MessageLocation(activity, index).also { itemLocations[itemId] = it } }
        }
    }

    private fun putOrigin(itemId: String, sourceMessageId: String?) {
        if (sourceMessageId.isNullOrBlank()) {
            itemOrigins.remove(itemId)
        } else {
            itemOrigins[itemId] = sourceMessageId
        }
    }

    private fun reindex(activity: ConversationActivity) {
        activity.items.forEachIndexed { index, item ->
            itemLocations[item.id] = MessageLocation(activity, index)
        }
    }

    private fun rebuildIndexes() {
        itemLocations.clear()
        activities.forEach(::reindex)
    }

    private val transactionDepth = ThreadLocal.withInitial { 0 }

    // Prompt admission and durable-snapshot application both own the active-turn
    // pointer and the transcript. Serializing them keeps a snapshot committed from
    // another thread from orphaning a turn admitted concurrently with it.
    private val turnAdmissionLock = Any()

    /**
     * All writes from one logical update share a single mutable snapshot. Nested
     * public mutations (for example restore -> applyReplayMetadata -> finishReplay)
     * reuse the outer snapshot so observers never see an intermediate transcript.
     */
    private fun <T> inTransaction(block: () -> T): T {
        if (transactionDepth.get() > 0) return block()
        transactionDepth.set(1)
        return try {
            Snapshot.withMutableSnapshot { block() }
        } finally {
            transactionDepth.set(0)
        }
    }

    /** Runs a grouped model update under one snapshot commit. */
    internal fun <T> writeTransaction(block: () -> T): T = inTransaction(block)

    private data class MessageLocation(val activity: ConversationActivity, val itemIndex: Int)

    private fun groupActivities(messages: List<ConversationItem>): List<ConversationActivity> {
        val builders = mutableListOf<ActivityBuilder>()
        var current: ActivityBuilder? = null

        fun startActivity(id: String): ActivityBuilder = ActivityBuilder(id).also {
            builders += it
            current = it
        }

        fun activityFor(message: ConversationItem): ActivityBuilder = current ?: startActivity("activity-${message.id}")

        messages.forEach { message ->
            val target = when (message) {
                is ConversationItem.User -> {
                    if (message.internalOnly) {
                        activityFor(message)
                    } else if (current?.isTurnBoundaryOnly() == true) {
                        current
                    } else {
                        startActivity("activity-${message.id}")
                    }
                }

                is ConversationItem.System -> {
                    if (message.turnBoundary) startActivity("activity-${message.id}") else activityFor(message)
                }

                is ConversationItem.Assistant -> activityFor(message)
            }
            target.add(message)
        }

        return builders.map { it.build() }
    }
}

internal data class ToolChange(
    val previous: ConversationItem.Assistant.ToolItem?,
    val current: ConversationItem.Assistant.ToolItem,
)

internal sealed interface TurnAdmissionResult {
    data class Accepted(val activityId: String, val visibleUserTurnOrdinal: Int?) : TurnAdmissionResult

    data class Rejected(val reason: TurnRejectionReason) : TurnAdmissionResult
}

internal enum class TurnRejectionReason {
    SESSION_NOT_READY,
    CONTEXT_LIMIT_REACHED,
    TURN_IN_PROGRESS,
}

@Stable
internal class ConversationActivity(val id: String) {
    val inputs: SnapshotStateList<ConversationInput> = mutableStateListOf()
    val items: SnapshotStateList<ConversationItem> = mutableStateListOf()

    val userAnchorId: String
        get() = items.firstOrNull { it is ConversationItem.User && !it.internalOnly }?.id
            ?: items.firstOrNull { it is ConversationItem.User }?.id
            ?: items.firstOrNull {
                it is ConversationItem.System && it.turnBoundary
            }?.id
            ?: items.firstOrNull()?.id
            ?: id

    var state: ActivityState by mutableStateOf(ActivityState.Running)
        private set

    var startedAt: Long by mutableStateOf(0)
        private set

    var completedAt: Long? by mutableStateOf(null)
        private set

    // Runtime-only watchdog data. Keep these outside Compose state so streaming
    // activity does not schedule an extra recomposition for every update.
    @Volatile
    var lastActivityAt: Long = 0
        private set

    val pendingUserInteractions = AtomicInteger()

    fun isTurnBoundaryOnly(): Boolean =
        inputs.isEmpty() && items.all { it is ConversationItem.System && it.turnBoundary }

    fun containsItem(itemId: String): Boolean = items.any { it.id == itemId }

    internal fun append(message: ConversationItem, input: ConversationInput?) {
        if (input != null) inputs += input
        items += message
        refreshContent()
    }

    internal fun replaceItem(index: Int, message: ConversationItem) {
        val previous = items[index]
        if (previous === message) {
            refreshContent()
            return
        }
        items[index] = message
        if (previous is ConversationItem.User && message is ConversationItem.User) {
            val inputIndex = inputs.indexOfFirst { it.id == previous.id }
            if (inputIndex >= 0) {
                inputs[inputIndex] = message.input.copy(delivery = inputs[inputIndex].delivery)
            }
        }
        refreshContent()
    }

    internal fun itemMutated(index: Int) {
        val message = items[index]
        if (message is ConversationItem.User) {
            val inputIndex = inputs.indexOfFirst { it.id == message.id }
            if (inputIndex >= 0) {
                inputs[inputIndex] = message.input.copy(delivery = inputs[inputIndex].delivery)
            }
        }
        refreshContent()
    }

    internal fun removeItemAt(index: Int): ConversationItem {
        val removed = items.removeAt(index)
        inputs.removeAll { it.id == removed.id }
        refreshContent()
        return removed
    }

    internal fun moveItemToEnd(index: Int) {
        val item = items.removeAt(index)
        items += item
        refreshContent()
    }

    internal fun markStopping() {
        if (state !is ActivityState.Finished) state = ActivityState.Stopping
    }

    internal fun releaseStopping() {
        if (state is ActivityState.Stopping) {
            state = ActivityState.Running
            refreshContent()
        }
    }

    internal fun beginResponseWait(at: Long) {
        lastActivityAt = at
        pendingUserInteractions.set(0)
    }

    internal fun markActivity(at: Long) {
        lastActivityAt = at
    }

    internal fun beginUserInteraction(at: Long) {
        pendingUserInteractions.incrementAndGet()
        lastActivityAt = at
    }

    internal fun endUserInteraction(at: Long) {
        pendingUserInteractions.updateAndGet { maxOf(0, it - 1) }
        lastActivityAt = at
    }

    internal fun finish(result: ActivityResult, completedAt: Long? = null) {
        state = ActivityState.Finished(result)
        pendingUserInteractions.set(0)
        this.completedAt = maxOf(
            this.completedAt ?: 0,
            completedAt ?: 0,
            items.maxOfOrNull { it.completedAt } ?: 0,
            startedAt,
        ).takeIf { it > 0 }
    }

    internal fun restoreContent(inputs: List<ConversationInput>, messages: List<ConversationItem>) {
        this.inputs.clear()
        this.inputs.addAll(inputs)
        this.items.clear()
        this.items.addAll(messages)
        refreshContent()
    }

    private fun refreshContent() {
        val messages = items.toList()
        refreshState(messages)
        startedAt = messages.firstOrNull()?.createdAt
            ?: inputs.firstOrNull()?.createdAt
            ?: startedAt
        completedAt = messages.maxOfOrNull { it.completedAt }?.takeIf { it > 0 } ?: completedAt
    }

    private fun refreshState(messages: List<ConversationItem>) {
        if (state is ActivityState.Stopping) return
        val hasRunningTool = messages.any { item ->
            item is ConversationItem.Assistant.ToolItem &&
                item.status() in setOf(ToolCallStatus.PENDING, ToolCallStatus.IN_PROGRESS)
        }
        val latestContent = messages.asReversed()
            .firstOrNull { it is ConversationItem.Assistant.Content }
            as? ConversationItem.Assistant.Content
        val latestState = latestContent?.state
        val creditCard = messages.asReversed().firstOrNull(::isCreditExhaustedItem) as? ConversationItem.System
        state = when {
            hasRunningTool || latestState is AssistantContentState.Streaming -> ActivityState.Running

            latestState is AssistantContentState.Interrupted -> ActivityState.Finished(
                ActivityResult.Cancelled(
                    error = latestState.errorText?.let { ActivityError(message = it) },
                ),
            )

            latestState is AssistantContentState.Failed -> ActivityState.Finished(
                ActivityResult.Failed(
                    ActivityError(
                        message = latestState.errorText,
                        type = (latestContent as? ConversationItem.Assistant.Text)
                            ?.creditExhausted
                            ?.let { if (it) CREDIT_INSUFFICIENT_ERROR_TYPE else null },
                    ),
                ),
            )

            creditCard != null -> ActivityState.Finished(
                ActivityResult.Failed(
                    ActivityError(
                        message = creditCard.text,
                        type = CREDIT_INSUFFICIENT_ERROR_TYPE,
                    ),
                ),
            )

            latestState is AssistantContentState.Completed ->
                ActivityState.Finished(ActivityResult.Completed)

            else -> state
        }
    }
}

private fun inferredResult(
    items: List<ConversationItem>,
    emptyResult: ActivityResult = ActivityResult.Running,
): ActivityResult {
    val hasRunningTool = items.any { item ->
        item is ConversationItem.Assistant.ToolItem &&
            item.status() in setOf(ToolCallStatus.PENDING, ToolCallStatus.IN_PROGRESS)
    }
    if (hasRunningTool) return ActivityResult.Running
    val creditCard = items.asReversed().firstOrNull(::isCreditExhaustedItem) as? ConversationItem.System
    val output = items.asReversed()
        .filterIsInstance<ConversationItem.Assistant.Content>()
        .firstOrNull()
        ?: return when {
            creditCard != null -> ActivityResult.Failed(
                ActivityError(
                    message = creditCard.text,
                    type = CREDIT_INSUFFICIENT_ERROR_TYPE,
                ),
            )

            items.any { it is ConversationItem.Assistant.ToolItem } -> ActivityResult.Completed

            else -> emptyResult
        }
    return when (val state = output.state) {
        AssistantContentState.Streaming -> ActivityResult.Running

        AssistantContentState.Completed -> ActivityResult.Completed

        is AssistantContentState.Interrupted -> ActivityResult.Cancelled(
            error = state.errorText?.let { ActivityError(message = it) },
        )

        is AssistantContentState.Failed -> ActivityResult.Failed(
            ActivityError(
                message = state.errorText,
                type = (output as? ConversationItem.Assistant.Text)
                    ?.creditExhausted
                    ?.let { if (it) CREDIT_INSUFFICIENT_ERROR_TYPE else null },
            ),
        )
    }
}

private class ActivityBuilder(private val id: String) {
    private val messages = mutableListOf<ConversationItem>()

    fun add(message: ConversationItem) {
        messages += message
    }

    fun isTurnBoundaryOnly(): Boolean = messages.all { (it as? ConversationItem.System)?.turnBoundary == true }

    fun build(): ConversationActivity = ConversationActivity(id).also { activity ->
        activity.restoreContent(
            inputs = messages
                .filterIsInstance<ConversationItem.User>()
                .filterNot { it.internalOnly }
                .map { it.input },
            messages = messages,
        )
    }
}

internal data class ReplayMetadataResult(
    val completed: Int = 0,
    val localUserCount: Int = 0,
    val serverUserCount: Int = 0,
    val missingAgentIds: Set<String> = emptySet(),
)

internal data class ReplayFinishResult(val completed: Int, val errors: Int)

internal data class ConversationInput(
    val id: String,
    val prompt: Prompt,
    val delivery: PromptDelivery? = null,
    val createdAt: Long,
    val admittedSeq: Long? = null,
    val promotedSeq: Long? = null,
) {
    val text: String get() = prompt.text
    val fileReferences: List<FileReference> get() = prompt.toFileReferences()

    companion object {
        fun fromPrompt(
            id: String,
            prompt: Prompt,
            createdAt: Long = System.currentTimeMillis(),
            delivery: PromptDelivery? = null,
            admittedSeq: Long? = null,
            promotedSeq: Long? = null,
        ): ConversationInput = ConversationInput(
            id = id,
            prompt = prompt,
            delivery = delivery,
            createdAt = createdAt,
            admittedSeq = admittedSeq,
            promotedSeq = promotedSeq,
        )

        fun text(
            id: String,
            text: String,
            createdAt: Long = System.currentTimeMillis(),
            delivery: PromptDelivery? = null,
        ): ConversationInput = fromPrompt(
            id = id,
            prompt = Prompt(listOf(PromptPart.Text(text))),
            createdAt = createdAt,
            delivery = delivery,
        )
    }
}

internal enum class PromptDelivery {
    STEER,
    QUEUE,
}

internal sealed interface ActivityState {
    data object Running : ActivityState
    data object Stopping : ActivityState
    data class Finished(val result: ActivityResult) : ActivityState
}

internal fun ActivityState.displayStatusCode(): String? = when (this) {
    ActivityState.Running -> null

    ActivityState.Stopping -> null

    is ActivityState.Finished -> when (result) {
        ActivityResult.Completed -> null

        is ActivityResult.Cancelled -> "stopped"

        is ActivityResult.Failed,
        is ActivityResult.Incomplete,
        -> "failed"

        ActivityResult.Unknown -> null

        ActivityResult.Running -> null
    }
}

internal sealed interface ActivityResult {
    data object Running : ActivityResult

    data object Completed : ActivityResult

    data class Incomplete(val reason: IncompleteReason) : ActivityResult

    data class Cancelled(val error: ActivityError? = null) : ActivityResult

    data class Failed(val error: ActivityError) : ActivityResult

    data object Unknown : ActivityResult
}

internal enum class IncompleteReason {
    MAX_TOKENS,
    MAX_TURN_REQUESTS,
    OUTPUT_LENGTH,
    REFUSED,
    UNKNOWN,
}

internal data class ActivityError(
    val name: String? = null,
    val message: String? = null,
    val type: String? = null,
    val statusCode: Int? = null,
)

internal enum class SubagentMode {
    FOREGROUND,
    BACKGROUND,
}

/**
 * A link between the parent task card and the subagent's independent conversation.
 * The child thread owns its own activities and results; this object must not duplicate them.
 */
internal data class SubagentLink(
    val id: String,
    val parentActivityId: String,
    val anchorItemId: String,
    val childThreadId: String,
    val mode: SubagentMode,
)
