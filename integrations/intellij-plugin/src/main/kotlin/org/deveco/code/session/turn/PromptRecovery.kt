package org.deveco.code.session.turn

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBusConnection
import org.deveco.code.session.SessionContext
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.hasVisibleUserParts
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.model.prompt.PromptPart
import java.util.concurrent.ConcurrentHashMap

/**
 * A prompt that settles before dispatch never reached the backend. Both cancellation
 * and failure should return its composer content to the user.
 */
internal fun TurnEvent.recoversDroppedPrompt(): Boolean = when (this) {
    is TurnEvent.Settled ->
        !refined && !dispatched &&
            (result is ActivityResult.Cancelled || result is ActivityResult.Failed)

    else -> false
}

internal class PromptRecovery(
    private val context: SessionContext,
    connection: MessageBusConnection,
    private val markInterrupted: (notBeforeMs: Long) -> Unit,
    private val onSettled: () -> Unit = {},
    private val log: Logger = Logger.getInstance(PromptRecovery::class.java),
) : TurnEventListener {
    private val chatSession get() = context.chatSession
    private val recoveries = ConcurrentHashMap<String, Recovery>()

    data class Recovery(
        val userItemId: String,
        val draft: String?,
        val pendingRestore: String?,
        val attachments: List<PromptPart>,
        val fileRefs: List<FileReference>,
        val turnStartMs: Long,
        val userMsgIndex: Int?,
    )

    fun register(turnId: String, recovery: Recovery) {
        recoveries[turnId] = recovery
    }

    fun register(
        turnId: String,
        userItemId: String,
        draft: String?,
        pendingRestore: String?,
        contextDraft: PromptDraft,
        attachments: List<PromptPart>,
        fileReferences: List<FileReference>,
        turnStartMs: Long,
        skipsReplayIndex: Boolean,
        promptText: String,
        replayableSlashText: Boolean,
    ) {
        val userMsgIndex = SessionStorage.legacyUserMsgIndex(
            context.project,
            context.sessionId,
            skipsReplayIndex,
        )
        userMsgIndex?.let {
            SessionStorage.persistPromptArtifacts(
                project = context.project,
                sessionId = context.sessionId,
                userMsgIndex = it,
                originalText = contextDraft.text.trim(),
                promptText = promptText,
                attachments = attachments,
                fileReferences = fileReferences,
                replayableSlashText = replayableSlashText,
            )
        }
        register(
            turnId,
            Recovery(
                userItemId = userItemId,
                draft = draft,
                pendingRestore = pendingRestore,
                attachments = attachments,
                fileRefs = fileReferences,
                turnStartMs = turnStartMs,
                userMsgIndex = userMsgIndex,
            ),
        )
    }

    fun consume(turnId: String): Recovery? = recoveries.remove(turnId)

    fun onDispatched(turnId: String) {
        recoveries[turnId]?.userMsgIndex?.let {
            SessionStorage.setBackendUserMsgCount(context.project, context.sessionId, it + 1)
        }
    }

    fun discardPrepared(turnId: String) {
        recoveries[turnId]?.userMsgIndex?.let {
            SessionStorage.discardPromptArtifacts(context.project, context.sessionId, it)
        }
    }

    fun markTurnInterrupted(turnId: String) {
        recoveries[turnId]?.userMsgIndex?.let {
            SessionStorage.markInterrupted(context.project, context.sessionId, it)
        }
    }

    fun clearTurnInterrupted(turnId: String) {
        recoveries[turnId]?.userMsgIndex?.let {
            SessionStorage.clearInterrupted(context.project, context.sessionId, it)
        }
    }

    init {
        connection.subscribeTurnEvents(this)
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (!event.recoversDroppedPrompt()) return
        if (event.sessionId != context.sessionId) return
        val settled = event as? TurnEvent.Settled ?: return
        val recovery = consume(event.activityId) ?: return
        context.sessionUpdateQueue.enqueue {
            recallDroppedPrompt(recovery, removeFailedShells = settled.result is ActivityResult.Cancelled)
        }
    }

    fun recallDroppedPrompt(recovery: Recovery, removeFailedShells: Boolean = false) {
        val items = context.conversation.items()
        if (removeFailedShells) {
            // A user-cancelled no-output turn is retracted as a whole. A durable
            // snapshot may already have painted its canonical assistant or tool
            // rows before this recall runs; removing only the local user row
            // would leave an orphan answer behind.
            droppedTurnRange(items, recovery.userItemId, recovery.turnStartMs)?.forEach { index ->
                context.conversation.removeMessage(items[index].id)
            }
        } else {
            items.filter { item ->
                item.id == recovery.userItemId || isAbortedAgentShell(item, recovery.turnStartMs)
            }.forEach { context.conversation.removeMessage(it.id) }
        }
        restoreComposer(recovery)
    }

    private fun restoreComposer(recovery: Recovery) {
        if (recovery.pendingRestore != null && chatSession.pendingPromptDraft == null) {
            chatSession.pendingPromptDraft = PromptDraft().apply { text = recovery.pendingRestore }
        }
        if (!recovery.draft.isNullOrBlank() && chatSession.restoreDraft == null) {
            chatSession.restoreDraft = recovery.draft
        }
        recovery.attachments.forEach(chatSession.draft::addContextPart)
        recovery.fileRefs.forEach(chatSession.draft::addFileReference)
        chatSession.markSnapshotDirty()
    }

    fun retractCancelledTurn(turnId: String, notBeforeMs: Long) {
        val recovery = consume(turnId) ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            val outcome = runCatching { deleteTurnMessagesFromLastUser(notBeforeMs) }
                .getOrElse {
                    log.warn("Retract: backend delete failed, sessionId=${context.sessionId}", it)
                    RetractionOutcome.FAILED
                }
            log.info("Retract: sessionId=${context.sessionId}, outcome=$outcome, notBeforeMs=$notBeforeMs")
            if (outcome == RetractionOutcome.DELETED && recovery.userMsgIndex != null &&
                SessionStorage.isLegacyConversation(context.project, context.sessionId)
            ) {
                runCatching {
                    SessionStorage.setBackendUserMsgCount(
                        context.project,
                        context.sessionId,
                        recovery.userMsgIndex,
                    )
                    SessionStorage.discardPromptArtifacts(
                        context.project,
                        context.sessionId,
                        recovery.userMsgIndex,
                    )
                }.onFailure {
                    log.warn("Retract: bookkeeping rollback failed, sessionId=${context.sessionId}", it)
                }
            }
            context.sessionUpdateQueue.enqueue {
                chatSession.status.recoverySettled(true)
                if (outcome == RetractionOutcome.NO_DURABLE_TURN) {
                    recovery.userMsgIndex?.let {
                        SessionStorage.discardPromptArtifacts(context.project, context.sessionId, it)
                    }
                    recallDroppedPrompt(recovery, removeFailedShells = true)
                } else if (outcome == RetractionOutcome.DELETED) {
                    recallDroppedPrompt(recovery, removeFailedShells = true)
                } else {
                    recovery.userMsgIndex?.let {
                        SessionStorage.markInterrupted(context.project, context.sessionId, it)
                    }
                    markInterrupted(notBeforeMs)
                    // Deleting the durable turn failed, so keep the transcript
                    // rows, but never lose the prompt content the user stopped.
                    restoreComposer(recovery)
                }
                chatSession.markSnapshotDirty()
                // No-output cancellations keep readiness false until the
                // retraction finishes, so the settlement listener cannot drain
                // an interjected prompt. Drain it once the session is ready.
                onSettled()
            }
        }
    }

    private enum class RetractionOutcome {
        DELETED,
        NO_DURABLE_TURN,
        FAILED,
    }

    private fun deleteTurnMessagesFromLastUser(notBeforeMs: Long): RetractionOutcome {
        // The backend can still be unwinding a cancelled tool call and persist
        // its assistant message just after the terminal error. Give it a short
        // grace period so the retraction deletes the whole turn, not only the
        // user anchor and leaves an orphan reply behind.
        Thread.sleep(300)
        repeat(2) { attempt ->
            if (attempt > 0) Thread.sleep(300)
            val messages = runCatching { context.acp.sessionMessages(context.sessionId) }
                .onFailure { log.warn("Retract: listing messages failed, sessionId=${context.sessionId}", it) }
                .getOrNull() ?: return@repeat
            if (messages.isEmpty()) {
                if (attempt == 0) return@repeat
                return RetractionOutcome.NO_DURABLE_TURN
            }
            val users = messages.filter { it.hasVisibleUserParts() }.sortedBy { it.createdAt }
            val anchor = if (notBeforeMs > 0) {
                users.firstOrNull { it.createdAt >= notBeforeMs }
            } else {
                users.lastOrNull()
            } ?: run {
                if (attempt == 0) return@repeat
                return RetractionOutcome.NO_DURABLE_TURN
            }
            if (users.count { it.createdAt == anchor.createdAt } != 1) return RetractionOutcome.FAILED
            val nextUserCreatedAt = users.firstOrNull { it.createdAt > anchor.createdAt }?.createdAt
            val scope = messages.filter {
                it.createdAt >= anchor.createdAt &&
                    (nextUserCreatedAt == null || it.createdAt < nextUserCreatedAt)
            }
            if (scope.count { it.hasVisibleUserParts() } != 1) return RetractionOutcome.FAILED
            val ok = scope
                .sortedByDescending { it.createdAt }
                .all { message ->
                    runCatching { context.acp.deleteMessage(context.sessionId, message.id) }.getOrElse {
                        log.warn(
                            "Retract: deleting message ${message.id} failed, sessionId=${context.sessionId}",
                            it,
                        )
                        false
                    }
                }
            if (ok) return RetractionOutcome.DELETED
        }
        return RetractionOutcome.FAILED
    }
}

internal fun droppedTurnRange(items: List<ConversationItem>, userItemId: String, turnStartMs: Long): IntRange? {
    val userIndex = items.indexOfFirst { it.id == userItemId }
    val start = userIndex.takeIf { it >= 0 }
        ?: items.indexOfFirst { it.createdAt >= turnStartMs }
    if (start < 0) return null
    val endExclusive = items.drop(start + 1)
        .indexOfFirst {
            (it is ConversationItem.User && !it.internalOnly) ||
                (it is ConversationItem.System && (it.turnBoundary || it.compactionDivider))
        }
        .let { if (it < 0) items.size else start + 1 + it }
    return start until endExclusive
}

// Only interrupted placeholders are shells from the dropped turn. A Failed placeholder is the
// error card we intentionally keep so the user sees why the prompt was not sent.
internal fun isAbortedAgentShell(item: ConversationItem, turnStartMs: Long): Boolean = turnStartMs > 0 &&
    item is ConversationItem.Assistant.Text &&
    item.interrupted &&
    item.text.isBlank() &&
    item.createdAt >= turnStartMs
