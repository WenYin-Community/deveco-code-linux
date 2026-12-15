package org.deveco.code.session.turn

import com.agentclientprotocol.model.ContentBlock
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.promptActivityResult
import org.deveco.code.acp.toAcpBlocks
import org.deveco.code.session.SessionContext
import org.deveco.code.session.SessionTitlePolicy
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.TurnAdmissionResult
import org.deveco.code.session.model.isCreditFailureType
import org.deveco.code.session.model.localizedCreditExhaustedError
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.replay.canonicalActivityResult
import org.deveco.code.session.replay.terminalAssistantMessage
import org.deveco.code.session.tool.TodoDockStatus
import org.deveco.code.util.runInEdt
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class PromptTurn(
    private val context: SessionContext,
    private val log: Logger = Logger.getInstance(PromptTurn::class.java),
) {
    private val sessionId: () -> String = { context.sessionId }
    private val service get() = context.acp
    private val project get() = context.project
    private val chatSession get() = context.chatSession
    private val conversation get() = chatSession.conversation
    private val enqueueUi: (() -> Unit) -> Unit = context::updateUi
    private val isMemoryLimitReached: () -> Boolean = {
        conversation.tokenUsage.memoryLimitReached
    }

    private companion object {
        const val CANONICAL_FAILURE_ATTEMPTS = 5
        const val CANONICAL_FAILURE_RETRY_MS = 100L
        const val MAX_LOCAL_TITLE_LENGTH = 80
    }

    @Volatile
    private var timeoutCompletion: ((String, String) -> Unit)? = null

    // Completion of the turn whose prompt RPC is still open, so a terminal
    // stream error settles through the same path instead of waiting for the RPC.
    @Volatile
    private var activeCompletion: ((ActivityResult) -> Boolean)? = null

    fun submit(
        draft: PromptDraft = chatSession.draft,
        messageId: String? = null,
        onRequestFinished: (() -> Unit)? = null,
    ): Boolean = submit(draft, pending = null, messageId = messageId, onRequestFinished = onRequestFinished)

    fun submitPending(
        pending: PromptDraft,
        draft: PromptDraft = chatSession.draft,
        messageId: String? = null,
        onRequestFinished: (() -> Unit)? = null,
    ): Boolean = submit(draft, pending, messageId, onRequestFinished)

    private fun submit(
        draft: PromptDraft,
        pending: PromptDraft?,
        messageId: String?,
        onRequestFinished: (() -> Unit)?,
    ): Boolean {
        if (!chatSession.status.ready || isMemoryLimitReached()) return false
        val directText = draft.text.trim()
        val contextDraft = pending?.mergedWith(draft) ?: draft
        val typedText = contextDraft.text.trim()
        if (pending == null && !contextDraft.hasContent) return false
        val promptText = contextDraft.transportText()
        val unsupportedAdvice = contextDraft.unsupportedAttachmentAdvice()
        val contextParts = contextDraft.parts.toList()
        val contextAttachments = contextDraft.attachments.toList()
        val contextFileRefs = contextDraft.fileReferences.toList()
        if (unsupportedAdvice != null) {
            conversation.appendRejectedPrompt(
                PromptDraft.promptOf(typedText, emptyList(), promptText),
                unsupportedAdvice,
            )
            chatSession.promptHistory.resetNavigation()
            return false
        }
        if (pending == null) {
            draft.clearContext()
        } else {
            chatSession.draft.clearContext()
            pending.clear()
        }
        val prompt = PromptDraft.promptOf(typedText, contextParts, expandedTextSnapshot = null)
        val commandText = prompt.firstText
        val skipsReplayIndex = context.sessionCommands.skipsReplayIndex(commandText)
        val internalOnly = context.sessionCommands.isInternalOnlyCommand(commandText)
        val compactionDivider = context.sessionCommands.isCompactCommand(commandText)
        val input = ConversationInput.fromPrompt(
            id = newPromptId(),
            prompt = prompt.copy(
                expandedTextSnapshot = context.sessionCommands.expandedSlashEcho(commandText),
            ),
            createdAt = System.currentTimeMillis(),
        )
        // A snapshot fetched before this turn describes the previous transcript.
        // Invalidate it before the turn becomes active, not after.
        context.onPromptSubmitting()
        val admission = chatSession.admitTurn(input, internalOnly) as? TurnAdmissionResult.Accepted ?: return false
        val admittedUser = conversation.message(input.id) as? ConversationItem.User ?: return false
        val anchor = when {
            compactionDivider -> conversation.appendCompactionDivider(createdAt = input.createdAt)
            internalOnly -> conversation.appendTurnBoundary(createdAt = input.createdAt)
            else -> null
        }
        val turnId = anchor
            ?.let { conversation.activityForItem(it.id)?.id }
            ?.also(conversation::retargetTurn)
            ?: admission.activityId
        chatSession.promptHistory.resetNavigation()
        val promptTitle = if (
            !internalOnly &&
            !compactionDivider &&
            conversation.isFirstUserActivity(turnId)
        ) {
            SessionTitlePolicy.fromFirstPrompt(typedText).take(MAX_LOCAL_TITLE_LENGTH)
                .takeIf { !SessionTitlePolicy.isUntitled(it) }
        } else {
            null
        }
        project.messageBus.publishTurnEvent(
            TurnEvent.Started(sessionId = sessionId(), activityId = turnId, promptTitle = promptTitle),
        )
        val turnStartMs = System.currentTimeMillis()
        chatSession.turnTiming.begin(turnStartMs)
        context.sessionCommands.updateDebugMode(commandText)
        if (internalOnly) chatSession.markSnapshotDirty()
        val userItem = anchor ?: admittedUser
        context.promptRecovery.register(
            turnId = turnId,
            userItemId = userItem.id,
            draft = if (pending == null) typedText else directText.takeIf { it.isNotBlank() },
            pendingRestore = pending?.text?.trim(),
            contextDraft = contextDraft,
            attachments = contextAttachments,
            fileReferences = contextFileRefs,
            turnStartMs = turnStartMs,
            skipsReplayIndex = skipsReplayIndex,
            promptText = promptText,
            replayableSlashText = context.sessionCommands.savesReplayableSlashText(commandText),
        )
        dispatchAccepted(
            turnId = turnId,
            input = input,
            userItem = userItem,
            direct = pending == null,
            onDispatched = { context.promptRecovery.onDispatched(turnId) },
            discardPrepared = { context.promptRecovery.discardPrepared(turnId) },
            onInterrupted = { context.promptRecovery.markTurnInterrupted(turnId) },
            onCompleted = { context.promptRecovery.clearTurnInterrupted(turnId) },
            messageId = messageId,
            onRequestFinished = onRequestFinished,
        )
        return true
    }

    fun stop() {
        conversation.requestStop()
        if (chatSession.status.stopping) return
        chatSession.status.stopRequested(MyMessageBundle.message("session.status.stopping"))
        runPooled {
            runCatching { service.cancelSession(sessionId()) }
                .onFailure { error ->
                    log.warn("session/cancel dispatch failed, sessionId=${sessionId()}", error)
                    project.runInEdt {
                        releaseStopping()
                    }
                }
        }
    }

    fun onLiveTurnEvent(isResponding: () -> Boolean) {
        if (!conversation.stopRequested || !chatSession.status.stopping || !isResponding()) return
        chatSession.status.stopReleased()
        runPooled {
            runCatching { service.cancelSession(sessionId()) }
                .onFailure { error ->
                    log.warn("Cancel re-send on live turn events failed, sessionId=${sessionId()}", error)
                }
        }
    }

    fun timeout(activityId: String, message: String) {
        log.warn("Prompt turn watchdog expired: activityId=$activityId, sessionId=${sessionId()}, $message")
        timeoutCompletion?.invoke(activityId, message)
    }

    fun releaseStopping() {
        chatSession.status.stopReleased()
        conversation.releaseStop()
    }

    /**
     * Settles the active turn from a terminal error the stream already rendered.
     *
     * The provider may hold the prompt RPC open while it retries, so waiting for
     * the RPC's completion would leave the composer in "Generating" long after
     * the error card appeared. The card is already in the transcript; this only
     * closes the turn, and the late RPC result is ignored by the claim.
     */
    fun failActiveTurn(error: ActivityError): Boolean {
        val complete = activeCompletion ?: return false
        // A stop requested before the terminal error owns the outcome. The
        // backend may still be unwinding a blocked tool call and report an
        // error afterwards; surfacing that as Failed would skip the cancelled
        // turn's prompt recall and leave the composer empty.
        val completion = terminalErrorOutcome(conversation.stopRequested, error)
        val settled = complete(completion)
        if (settled) {
            log.info(
                "Prompt turn settled from terminal stream error: sessionId=${sessionId()}",
            )
        }
        return settled
    }

    private fun dispatchAccepted(
        turnId: String,
        input: ConversationInput,
        userItem: ConversationItem,
        direct: Boolean,
        onDispatched: () -> Unit,
        discardPrepared: () -> Unit,
        onInterrupted: () -> Unit,
        onCompleted: () -> Unit,
        messageId: String?,
        onRequestFinished: (() -> Unit)?,
    ) {
        val promptDispatched = AtomicBoolean(false)
        val completionClaimed = AtomicBoolean(false)
        val requestFinished = AtomicBoolean(false)
        val responseUserMessageId = AtomicReference<String?>(null)
        val notifyRequestFinished = {
            if (requestFinished.compareAndSet(false, true)) onRequestFinished?.invoke()
        }
        val onDone: (ActivityResult) -> Boolean = { completion ->
            if (claimCompletion(conversation.isCurrentTurn(turnId), completionClaimed)) {
                activeCompletion = null
                timeoutCompletion = null
                val finish = { result: ActivityResult ->
                    completeTurn(
                        turnId = turnId,
                        userItem = userItem,
                        direct = direct,
                        promptDispatched = promptDispatched,
                        completion = result,
                        responseUserMessageId = responseUserMessageId.get(),
                        onDispatched = onDispatched,
                        onInterrupted = onInterrupted,
                        onCompleted = onCompleted,
                    )
                }
                if (completion is ActivityResult.Failed) {
                    runPooled {
                        finish(loadCanonicalFailure(turnId, userItem, completion))
                    }
                } else {
                    finish(completion)
                }
                true
            } else {
                false
            }
        }
        activeCompletion = onDone
        timeoutCompletion = timeoutCompletionHandler(turnId) { result -> onDone(result) }
        // A /compact turn is maintenance: it must not raise a desktop notification.
        val notifyOutcome = !context.sessionCommands.isCompactCommand(input.prompt.text)
        if (input.prompt.contextParts.isEmpty()) {
            promptDispatched.set(true)
            try {
                service.prompt(
                    sessionId(),
                    input.prompt.text,
                    onUserId = responseUserMessageId::set,
                    onDone = { result ->
                        notifyRequestFinished()
                        onDone(result)
                    },
                    notifyOutcome = notifyOutcome,
                    messageId = messageId,
                )
            } catch (error: Exception) {
                notifyRequestFinished()
                onDone(promptActivityResult(error = error, stopReason = null))
            }
            return
        }
        runPooled {
            try {
                if (!conversation.isCurrentTurn(turnId) || conversation.stopRequested) {
                    discardPrepared()
                    notifyRequestFinished()
                    onDone(
                        ActivityResult.Cancelled(
                            ActivityError(message = "Stopped during attachment preparation"),
                        ),
                    )
                    return@runPooled
                }
                val blocks = input.prompt.toAcpBlocks { conversation.stopRequested }
                if (!conversation.isCurrentTurn(turnId) || conversation.stopRequested) {
                    discardPrepared()
                    notifyRequestFinished()
                    onDone(
                        ActivityResult.Cancelled(
                            ActivityError(message = "Stopped during attachment preparation"),
                        ),
                    )
                    return@runPooled
                }
                dispatchPrepared(
                    turnId,
                    blocks,
                    promptDispatched,
                    notifyOutcome,
                    responseUserMessageId,
                    messageId,
                ) { result ->
                    notifyRequestFinished()
                    onDone(result)
                }
            } catch (error: Exception) {
                if (!promptDispatched.get()) discardPrepared()
                notifyRequestFinished()
                onDone(promptActivityResult(error = error, stopReason = null))
            }
        }
    }

    private fun dispatchPrepared(
        turnId: String,
        blocks: List<ContentBlock>,
        promptDispatched: AtomicBoolean,
        notifyOutcome: Boolean,
        responseUserMessageId: AtomicReference<String?>,
        messageId: String?,
        onDone: (ActivityResult) -> Unit,
    ) {
        if (!conversation.isCurrentTurn(turnId) || conversation.stopRequested) {
            onDone(ActivityResult.Cancelled(ActivityError(message = "Prompt turn is no longer active")))
            return
        }
        promptDispatched.set(true)
        service.prompt(
            sessionId(),
            blocks,
            onUserId = responseUserMessageId::set,
            onDone = onDone,
            notifyOutcome = notifyOutcome,
            messageId = messageId,
        )
    }

    private fun completeTurn(
        turnId: String,
        userItem: ConversationItem,
        direct: Boolean,
        promptDispatched: AtomicBoolean,
        completion: ActivityResult,
        responseUserMessageId: String?,
        onDispatched: () -> Unit,
        onInterrupted: () -> Unit,
        onCompleted: () -> Unit,
    ) {
        val cancelled = completion is ActivityResult.Cancelled
        val promptError = completion is ActivityResult.Failed
        val failure = (completion as? ActivityResult.Failed)?.error
        val failureMessage = failure?.message
            ?.takeIf { it.isNotBlank() }
            ?: if (promptError) MyMessageBundle.message("session.error.failed") else null
        val creditFailure = isCreditFailureType(failure?.type)
        if (cancelled) conversation.markStopped()
        if (promptDispatched.get()) onDispatched()
        val measuredDuration = chatSession.turnTiming.currentDuration()
        val duration = chatSession.turnTiming.finish(promptDispatched.get())
        val effectiveTurnStart = if (measuredDuration > 0) {
            System.currentTimeMillis() - measuredDuration
        } else {
            0
        }
        val turnWasCancelled = cancelled

        enqueueUi {
            responseUserMessageId?.let { sourceId ->
                if (userItem !is ConversationItem.User) return@let
                if (conversation.sourceMessageId(userItem) == null) {
                    conversation.bindSourceMessageId(userItem.id, sourceId)
                }
            }
            val turnHadOutput = conversation.activity(turnId)?.items
                ?.any(ConversationItem::hasGeneratedContent)
                ?: false
            val plan = planTurnCompletion(
                promptDispatched = promptDispatched.get(),
                cancelled = turnWasCancelled,
                promptError = promptError,
                turnHadOutput = turnHadOutput,
                isCurrentTurn = conversation.isCurrentTurn(turnId),
            )
            // Prompt recall/retraction is turn-scoped. It must run before the
            // current-turn guard: a pending snapshot can replace the active
            // activity, and consuming the recovery there would lose the draft
            // and attachments the user stopped.
            if (plan.recoverDroppedPrompt) {
                context.promptRecovery.consume(turnId)?.let {
                    context.promptRecovery.recallDroppedPrompt(it, removeFailedShells = turnWasCancelled)
                }
            }
            if (plan.retractCancelledTurn) {
                context.promptRecovery.retractCancelledTurn(turnId, effectiveTurnStart)
            }
            if (!plan.settle) {
                if (plan.consumeRecovery) context.promptRecovery.consume(turnId)
                if (turnWasCancelled && !conversation.isPrompting) releaseStopping()
                return@enqueueUi
            }
            val lastAgentText = conversation.items()
                .lastOrNull { it is ConversationItem.Assistant.Text }
                ?.text
                .orEmpty()
            val turnInterrupted = !cancelled && !promptError && (
                chatSession.todoDockItems.any { it.status == TodoDockStatus.IN_PROGRESS } &&
                    lastAgentText.isBlank()
                )
            if (promptDispatched.get() && duration != null && !cancelled && !promptError) {
                val lastAgentIndex = conversation.items().indexOfLast { it is ConversationItem.Assistant.Text }
                if (lastAgentIndex >= 0) {
                    (conversation.items()[lastAgentIndex] as ConversationItem.Assistant.Text).apply {
                        setState(AssistantContentState.Completed)
                        updateCompletedAt(createdAt + duration)
                    }
                }
            }
            if (cancelled) {
                when {
                    !promptDispatched.get() -> Unit

                    plan.retractCancelledTurn -> Unit

                    else -> {
                        if (!conversation.terminalErrorHandled) {
                            conversation.markLastAgentInterrupted(effectiveTurnStart)
                            onInterrupted()
                        }
                    }
                }
            } else {
                if (direct) onCompleted()
                // A terminal stream error already wrote the failure card; only
                // settle the turn here so the card is not appended twice.
                if (creditFailure) {
                    val errorText = failureMessage ?: MyMessageBundle.message("session.error.creditExhausted")
                    conversation.showCreditExhaustedForTurn(
                        activityId = turnId,
                        errorText = errorText,
                        cloudMessage = errorText.takeIf { localizedCreditExhaustedError(it) == null },
                    )
                } else if (!conversation.terminalErrorHandled) {
                    if (turnInterrupted) {
                        conversation.markLastAgentInterrupted(effectiveTurnStart)
                        onInterrupted()
                    } else {
                        val completed = conversation.completeLastAgentMessage(
                            durationMs = duration ?: 0,
                            appendPlaceholder = !promptError,
                        )
                        if (!completed && promptError) {
                            conversation.markLastAgentWithError(
                                failureMessage ?: MyMessageBundle.message("session.error.failed"),
                                appendPlaceholder = true,
                                preserveInterrupted = true,
                            )
                        }
                    }
                }
            }
            if (plan.consumeRecovery) context.promptRecovery.consume(turnId)
            val result = when {
                turnWasCancelled -> ActivityResult.Cancelled()

                completion is ActivityResult.Incomplete -> completion

                promptError -> ActivityResult.Failed(
                    failure?.copy(message = failureMessage) ?: ActivityError(message = failureMessage),
                )

                else -> ActivityResult.Completed
            }
            val settled = conversation.settleTurn(
                activityId = turnId,
                result = result,
                stopped = turnWasCancelled,
                completedAt = System.currentTimeMillis(),
            )
            if (!settled) return@enqueueUi
            project.messageBus.publishTurnEvent(
                TurnEvent.Settled(
                    sessionId = sessionId(),
                    activityId = turnId,
                    result = result,
                    userMessageId = conversation.sourceMessageId(userItem),
                    dispatched = promptDispatched.get(),
                    submittedFromComposer = true,
                ),
            )
        }
    }

    private fun runPooled(action: () -> Unit) {
        ApplicationManager.getApplication().executeOnPooledThread(action)
    }

    private fun loadCanonicalFailure(
        turnId: String,
        userItem: ConversationItem,
        fallback: ActivityResult.Failed,
    ): ActivityResult {
        val userMessageId = conversation.sourceMessageId(userItem)
        val turnUserOrdinal = conversation.visibleUserTurnOrdinal(turnId)
        repeat(CANONICAL_FAILURE_ATTEMPTS) { attempt ->
            val canonical = runCatching { service.sessionMessages(sessionId()) }
                .onFailure { log.debug("Canonical failure fetch failed, sessionId=${sessionId()}", it) }
                .getOrDefault(emptyList())
                .let { terminalAssistantMessage(it, userMessageId, turnUserOrdinal) }
                ?.let { canonicalActivityResult(it, acpFallback = fallback) }
            if (canonical is ActivityResult.Failed) return fallback.withCanonicalFailureReason(canonical)
            if (attempt < CANONICAL_FAILURE_ATTEMPTS - 1) {
                try {
                    Thread.sleep(CANONICAL_FAILURE_RETRY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return fallback
                }
            }
        }
        return fallback
    }

    private fun newPromptId(): String = "USER-${System.nanoTime()}"
}

/** HTTP may supply the reason for an ACP failure, but never changes the ACP terminal kind. */
internal fun ActivityResult.withCanonicalFailureReason(canonical: ActivityResult?): ActivityResult =
    if (this is ActivityResult.Failed && canonical is ActivityResult.Failed) canonical else this

internal fun timeoutCompletionHandler(turnId: String, onDone: (ActivityResult) -> Unit): (String, String) -> Unit =
    { timedOutActivityId, message ->
        if (timedOutActivityId == turnId) {
            onDone(ActivityResult.Failed(ActivityError(message = message)))
        }
    }

internal fun claimCompletion(isCurrentTurn: Boolean, claimed: AtomicBoolean): Boolean =
    isCurrentTurn && claimed.compareAndSet(false, true)

internal fun terminalErrorOutcome(stopRequested: Boolean, error: ActivityError): ActivityResult = if (stopRequested) {
    ActivityResult.Cancelled(error)
} else {
    ActivityResult.Failed(error)
}

internal data class TurnCompletionPlan(
    val recoverDroppedPrompt: Boolean,
    val retractCancelledTurn: Boolean,
    val consumeRecovery: Boolean,
    val settle: Boolean,
)

internal fun planTurnCompletion(
    promptDispatched: Boolean,
    cancelled: Boolean,
    promptError: Boolean,
    turnHadOutput: Boolean,
    isCurrentTurn: Boolean,
): TurnCompletionPlan {
    val recover = !promptDispatched && (cancelled || promptError)
    val retract = cancelled && promptDispatched && !turnHadOutput
    return TurnCompletionPlan(
        recoverDroppedPrompt = recover,
        retractCancelledTurn = retract,
        consumeRecovery = !recover && !retract,
        settle = isCurrentTurn,
    )
}
