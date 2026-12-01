package org.deveco.code.session.turn

import com.agentclientprotocol.model.ContentBlock
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.promptActivityResult
import org.deveco.code.acp.toAcpBlocks
import org.deveco.code.session.SessionContext
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.TurnAdmissionResult
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.tool.TodoDockStatus
import org.deveco.code.util.runInEdt
import java.util.concurrent.atomic.AtomicBoolean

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

    @Volatile
    private var timeoutCompletion: ((String, String) -> Unit)? = null

    // Completion of the turn whose prompt RPC is still open, so a terminal
    // stream error settles through the same path instead of waiting for the RPC.
    @Volatile
    private var activeCompletion: ((ActivityResult) -> Boolean)? = null

    fun submit(draft: PromptDraft = chatSession.draft): Boolean = submit(draft, pending = null)

    fun submitPending(pending: PromptDraft, draft: PromptDraft = chatSession.draft): Boolean = submit(draft, pending)

    private fun submit(draft: PromptDraft, pending: PromptDraft?): Boolean {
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
        if (pending == null) {
            draft.clearContext()
        } else {
            chatSession.draft.clearContext()
            pending.clear()
        }
        if (unsupportedAdvice != null) {
            conversation.appendRejectedPrompt(
                PromptDraft.promptOf(typedText, emptyList(), promptText),
                unsupportedAdvice,
            )
            chatSession.promptHistory.resetNavigation()
            return true
        }
        val skipsReplayIndex = context.sessionCommands.skipsReplayIndex(promptText)
        val internalOnly = context.sessionCommands.isInternalOnlyCommand(promptText)
        val compactionDivider = context.sessionCommands.isCompactCommand(promptText)
        val input = ConversationInput.fromPrompt(
            id = newPromptId(),
            prompt = PromptDraft.promptOf(
                typedText,
                contextParts,
                context.sessionCommands.expandedSlashEcho(promptText) ?: typedText,
            ),
            createdAt = System.currentTimeMillis(),
        )
        // A snapshot fetched before this turn describes the previous transcript.
        // Invalidate it before the turn becomes active, not after.
        context.onPromptSubmitting()
        val admission = chatSession.admitTurn(input, internalOnly) as? TurnAdmissionResult.Accepted ?: return false
        val admittedUser = conversation.message(input.id) as? ConversationItem.User ?: return false
        val anchor = when {
            compactionDivider -> conversation.appendCompactionDivider()
            internalOnly -> conversation.appendTurnBoundary()
            else -> null
        }
        val turnId = anchor
            ?.let { conversation.activityForItem(it.id)?.id }
            ?.also(conversation::retargetTurn)
            ?: admission.activityId
        chatSession.promptHistory.resetNavigation()
        project.messageBus.publishTurnEvent(
            TurnEvent.Started(sessionId = sessionId(), activityId = turnId),
        )
        val turnStartMs = System.currentTimeMillis()
        chatSession.turnTiming.begin(turnStartMs)
        context.sessionCommands.updateDebugMode(promptText)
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
            replayableSlashText = context.sessionCommands.savesReplayableSlashText(promptText),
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
    fun failActiveTurn(message: String): Boolean {
        val complete = activeCompletion ?: return false
        val settled = complete(ActivityResult.Failed(ActivityError(message = message)))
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
    ) {
        val promptDispatched = AtomicBoolean(false)
        val completionClaimed = AtomicBoolean(false)
        val onDone: (ActivityResult) -> Boolean = { completion ->
            if (claimCompletion(conversation.isCurrentTurn(turnId), completionClaimed)) {
                activeCompletion = null
                timeoutCompletion = null
                completeTurn(
                    turnId = turnId,
                    userItem = userItem,
                    direct = direct,
                    promptDispatched = promptDispatched,
                    completion = completion,
                    onDispatched = onDispatched,
                    onInterrupted = onInterrupted,
                    onCompleted = onCompleted,
                )
                true
            } else {
                false
            }
        }
        activeCompletion = onDone
        timeoutCompletion = timeoutCompletionHandler(turnId) { result -> onDone(result) }
        if (input.prompt.contextParts.isEmpty()) {
            promptDispatched.set(true)
            try {
                service.prompt(sessionId(), input.prompt.text) { result -> onDone(result) }
            } catch (error: Exception) {
                onDone(promptActivityResult(error = error, stopReason = null))
            }
            return
        }
        runPooled {
            try {
                if (!conversation.isCurrentTurn(turnId) || conversation.stopRequested) {
                    discardPrepared()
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
                    onDone(
                        ActivityResult.Cancelled(
                            ActivityError(message = "Stopped during attachment preparation"),
                        ),
                    )
                    return@runPooled
                }
                dispatchPrepared(turnId, blocks, promptDispatched) { result -> onDone(result) }
            } catch (error: Exception) {
                if (!promptDispatched.get()) discardPrepared()
                onDone(promptActivityResult(error = error, stopReason = null))
            }
        }
    }

    private fun dispatchPrepared(
        turnId: String,
        blocks: List<ContentBlock>,
        promptDispatched: AtomicBoolean,
        onDone: (ActivityResult) -> Unit,
    ) {
        if (!conversation.isCurrentTurn(turnId) || conversation.stopRequested) {
            onDone(ActivityResult.Cancelled(ActivityError(message = "Prompt turn is no longer active")))
            return
        }
        promptDispatched.set(true)
        service.prompt(sessionId(), blocks, onDone)
    }

    private fun completeTurn(
        turnId: String,
        userItem: ConversationItem,
        direct: Boolean,
        promptDispatched: AtomicBoolean,
        completion: ActivityResult,
        onDispatched: () -> Unit,
        onInterrupted: () -> Unit,
        onCompleted: () -> Unit,
    ) {
        val cancelled = completion is ActivityResult.Cancelled
        val promptError = completion is ActivityResult.Failed
        val failureMessage = (completion as? ActivityResult.Failed)?.error?.message
            ?.takeIf { it.isNotBlank() }
            ?: if (promptError) MyMessageBundle.message("session.error.failed") else null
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
            if (!conversation.isCurrentTurn(turnId)) {
                context.promptRecovery.consume(turnId)
                return@enqueueUi
            }
            val turnHadOutput = effectiveTurnStart > 0 && conversation.items().any {
                it.createdAt >= effectiveTurnStart &&
                    it !is ConversationItem.User &&
                    (it !is ConversationItem.Assistant.Text || it.text.isNotBlank())
            }
            val retracting = cancelled && promptDispatched.get() && !turnHadOutput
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

                    retracting -> context.promptRecovery.retractCancelledTurn(turnId, effectiveTurnStart)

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
                if (!conversation.terminalErrorHandled) {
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
            // A prompt that never reached the backend still owns a visible user
            // bubble and the composer content captured at submit time. Recover it
            // here instead of relying on the Settled listener: that listener runs
            // after settlement and can be skipped when another path consumes the
            // turn first, leaving the ghost bubble behind.
            val recoveredBeforeDispatch = !promptDispatched.get() && (turnWasCancelled || promptError)
            if (recoveredBeforeDispatch) {
                context.promptRecovery.consume(turnId)?.let(context.promptRecovery::recallDroppedPrompt)
            } else {
                context.promptRecovery.consume(turnId)
            }
            val result = when {
                turnWasCancelled -> ActivityResult.Cancelled()
                completion is ActivityResult.Incomplete -> completion
                promptError -> ActivityResult.Failed(ActivityError(message = failureMessage))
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

    private fun newPromptId(): String = "USER-${System.nanoTime()}"
}

internal fun timeoutCompletionHandler(turnId: String, onDone: (ActivityResult) -> Unit): (String, String) -> Unit =
    { timedOutActivityId, message ->
        if (timedOutActivityId == turnId) {
            onDone(ActivityResult.Failed(ActivityError(message = message)))
        }
    }

internal fun claimCompletion(isCurrentTurn: Boolean, claimed: AtomicBoolean): Boolean =
    isCurrentTurn && claimed.compareAndSet(false, true)
