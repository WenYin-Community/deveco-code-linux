package org.deveco.code.session.model

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.deveco.code.session.model.command.CommandCatalog
import org.deveco.code.session.model.command.isSubtaskCommand
import org.deveco.code.session.model.configuration.SessionConfiguration
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.TurnAdmissionResult
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.model.prompt.PromptHistory
import org.deveco.code.session.model.view.ConversationView
import org.deveco.code.session.status.SessionStatus
import org.deveco.code.session.tool.TodoDockItem
import org.deveco.code.session.usage.TurnTiming
import java.util.concurrent.atomic.AtomicLong

/** Complete state for one IDE chat session. */
@Stable
internal class ChatSession(
    val id: String,
    view: ConversationView = ConversationView(),
    configuration: SessionConfiguration = SessionConfiguration(),
    initialStatusText: String = "",
    turnTiming: TurnTiming = TurnTiming(),
) {
    val conversation = ConversationThread(id, configuration = configuration)
    val draft = PromptDraft()
    val promptHistory = PromptHistory(conversation)
    val view = view
    val configuration = configuration
    val status = SessionStatus(initialStatusText)
    val turnTiming = turnTiming
    private var lifecycleState by mutableStateOf(SessionLifecycleState())
    val lifecycle: SessionLifecycleState get() = lifecycleState

    val prompting: Boolean get() = conversation.isPrompting

    // Text handed back to the composer when a prompt was dropped during
    // attachment prep (stop before dispatch). One-shot: the composer consumes
    // and clears it. Mirrors the TUI's interrupt-before-output recall.
    var restoreDraft by mutableStateOf<String?>(null)
        internal set
    var pendingPromptDraft by mutableStateOf<PromptDraft?>(null)
        internal set
    var commandCatalog by mutableStateOf(CommandCatalog.empty())
        internal set
    var todoDockItems by mutableStateOf<List<TodoDockItem>>(emptyList())
        internal set

    // Refresh bookkeeping, not duplicate conversation state: bumped when a full durable
    // snapshot must be re-applied (recovery, subtask/compact/debug, or a skipped commit).
    // A version, not a flag: a refresh confirms only the version it started from, so a
    // mark raised while it was fetching keeps the session dirty for the next refresh.
    private val snapshotDirtyVersion = AtomicLong(0L)
    val snapshotDirty: Boolean get() = snapshotDirtyVersion.get() != 0L

    fun markSnapshotDirty() {
        snapshotDirtyVersion.incrementAndGet()
    }

    /** The dirty version a snapshot refresh must confirm after it commits, 0 when clean. */
    fun snapshotDirtyToken(): Long = snapshotDirtyVersion.get()

    /** Clears dirty only when no newer mark landed since [token] was read. */
    fun clearSnapshotDirty(token: Long) {
        if (token == 0L) return
        snapshotDirtyVersion.compareAndSet(token, 0L)
    }

    fun admitTurn(input: ConversationInput, internalOnly: Boolean = false): TurnAdmissionResult =
        conversation.admitTurn(
            input = input,
            ready = status.ready,
            memoryLimitReached = conversation.tokenUsage.memoryLimitReached,
            internalOnly = internalOnly || isSubtaskCommand(input.text, commandCatalog.subtaskCommandNames),
        )

    fun stagePromptDraft(draft: PromptDraft): Boolean {
        if (draft === this.draft || !draft.hasContent) return false
        pendingPromptDraft = draft
        return true
    }

    fun clearPendingPromptDraft() {
        pendingPromptDraft = null
    }

    fun clearDraft() {
        draft.clear()
        restoreDraft = null
    }

    fun clearSubmittedDraft(submitted: PromptDraft) {
        submitted.clear()
        if (submitted === draft) restoreDraft = null
    }

    fun clearDraftState() {
        draft.clear()
        restoreDraft = null
        pendingPromptDraft = null
    }

    internal fun updateLifecycle(transform: (SessionLifecycleState) -> SessionLifecycleState): SessionLifecycleState? =
        synchronized(this) {
            val current = lifecycleState
            val next = transform(current)
            if (next == current) return@synchronized null
            lifecycleState = next
            next
        }
}
