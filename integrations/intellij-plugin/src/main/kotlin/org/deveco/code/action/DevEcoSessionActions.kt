package org.deveco.code.action

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.model.FileReference
import org.deveco.code.sessions.SessionOps
import org.deveco.code.sessions.ui.SessionsUiState
import java.util.concurrent.CopyOnWriteArrayList

class DevEcoSessionActions(private val project: Project) {
    private val log = Logger.getInstance(DevEcoSessionActions::class.java)

    @Volatile
    var newSessionHandler: (() -> Unit)? = null

    @Volatile
    var stopSessionHandler: ((String) -> Unit)? = null

    @Volatile
    var promptSentHandler: ((String, String?) -> Unit)? = null

    /** Handler to jump to (reuse) an existing session with a file reference. */
    @Volatile
    internal var jumpToSessionHandler: ((String, FileReference) -> Unit)? = null

    // Toolbar creation guard: set by newSession(), cleared by sidebar state updates
    // (every list refresh ends with busy = false) and by its own failure paths. It spans
    // only the toolbar's own creation flow — bridge deliveries hold [deliveryGuard]
    // instead, precisely because this flag's lifetime is not theirs to own.
    @Volatile
    var busy: Boolean = false

    // Creation guard for a staged bridge delivery, claimed at dispatch and released by
    // the handoff lifecycle alone (consumption, supersession, settlement, pre-staging
    // failure). Separate from [busy] by construction: the sidebar's state writes can
    // clear busy mid-delivery, but no code path from them reaches this guard.
    internal val deliveryGuard = HandoffDeliveryGuard()

    // Staged handoffs, keyed by their target session. Keyed entries are isolated: a jump
    // or bridge delivery for one session never clobbers another's. The next-session slot
    // addresses whichever session a creation flow produces (Quick Chat, a jump whose
    // target was deleted) and is promoted to a keyed entry by that flow before its tab opens.
    private val handoffs = ChatHandoffMailbox()

    /** Last session ID targeted by a "Jump to DevEco Code" action, for sticky reuse. */
    @Volatile
    var lastJumpSessionId: String? = null

    private val uiStateListeners =
        CopyOnWriteArrayList<(((SessionsUiState) -> SessionsUiState) -> Unit)>()
    private val uiRefreshListeners = CopyOnWriteArrayList<() -> Unit>()

    internal fun addUiHandlers(onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit, onRefresh: () -> Unit) {
        uiStateListeners.add(onStateChange)
        uiRefreshListeners.add(onRefresh)
    }

    internal fun removeUiHandlers(
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
        onRefresh: () -> Unit,
    ) {
        uiStateListeners.remove(onStateChange)
        uiRefreshListeners.remove(onRefresh)
    }

    /** Stages [handoff] for the editor that binds [sessionId]. */
    internal fun stageHandoff(sessionId: String, handoff: PendingChatHandoff) {
        // A superseded bridge delivery held the delivery guard until consumption; the
        // replacing handoff will not release it, so release it here.
        if (handoffs.stage(sessionId, handoff)?.releaseGuardOnConsume == true) deliveryGuard.release()
    }

    /** Stages [handoff] for whichever session the next creation produces. */
    internal fun stageNextSessionHandoff(handoff: PendingChatHandoff) = handoffs.stageNext(handoff)

    /** Drops the next-session handoff; for callers that know no creation will consume it. */
    internal fun removeNextSessionHandoff() {
        handoffs.takeNext()
    }

    /** Promotes the next-session slot to a keyed entry once the created session id is known. */
    internal fun rekeyNextSessionHandoff(sessionId: String) = handoffs.rekeyNext(sessionId)

    /** Atomically takes the handoff staged for [sessionId], next-session slot as fallback. */
    internal fun takeHandoff(sessionId: String): PendingChatHandoff? = handoffs.take(sessionId)

    /** Removes [handoff] for [sessionId] only if it is still the staged instance. */
    internal fun removeHandoff(sessionId: String, handoff: PendingChatHandoff): Boolean =
        handoffs.remove(sessionId, handoff)

    // Project-level session operations: /new and the other action handlers must work
    // while the sidebar tool window is hidden — its Compose UI used to own them and is
    // disposed then. The sidebar subscribes its list state while composed (see
    // rememberSessionHandlers); until then the headless mirror below keeps busy tracking.
    internal val ops: SessionOps by lazy {
        SessionOps(
            project = project,
            service = project.getService(AcpClientService::class.java),
            sessionActions = this,
            workingDir = project.basePath ?: "",
        )
    }

    @Volatile
    private var headlessState = SessionsUiState()

    internal fun updateUiState(change: (SessionsUiState) -> SessionsUiState) {
        val wrapped: (SessionsUiState) -> SessionsUiState = { current ->
            val newState = change(current)
            if (!newState.busy) busy = false
            newState
        }
        for (listener in uiStateListeners) {
            try {
                listener(wrapped)
            } catch (error: RuntimeException) {
                log.warn("Session UI state listener failed", error)
            }
        }
        if (uiStateListeners.isNotEmpty()) return
        headlessState = wrapped(headlessState)
        if (!headlessState.busy) busy = false
    }

    private val effectiveOnStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit = { change ->
        updateUiState(change)
    }

    internal fun refreshUi() {
        for (listener in uiRefreshListeners) {
            try {
                listener()
            } catch (error: RuntimeException) {
                log.warn("Session UI refresh listener failed", error)
            }
        }
    }

    private val effectiveOnRefresh: () -> Unit = { refreshUi() }

    init {
        newSessionHandler = {
            ops.createNewSession(
                onStateChange = effectiveOnStateChange,
                onRefresh = effectiveOnRefresh,
            )
        }
        stopSessionHandler = { id -> ops.stopSession(id) }
        jumpToSessionHandler = { sessionId, fileRef ->
            ops.jumpToSession(
                sessionId = sessionId,
                fileRef = fileRef,
                onStateChange = effectiveOnStateChange,
                onRefresh = effectiveOnRefresh,
            )
        }
        promptSentHandler = { sessionId, promptTitle ->
            ops.promptSent(sessionId, promptTitle, effectiveOnStateChange)
        }
    }

    /**
     * Runs the new-session handler under the creation guards: rejected while a toolbar
     * creation is already in flight or while a bridge delivery is staged and unconsumed,
     * and when no handler is registered (the tool window is not composed yet); a staged
     * next-session handoff then simply waits for a later creation to consume it.
     */
    fun newSession(): Boolean {
        if (busy || deliveryGuard.inFlight) return false
        val handler = newSessionHandler ?: return false
        busy = true
        try {
            handler.invoke()
        } catch (error: Throwable) {
            busy = false
            throw error
        }
        return true
    }

    fun stopSession(sessionId: String) {
        stopSessionHandler?.invoke(sessionId)
    }

    fun promptSent(sessionId: String, promptTitle: String? = null) {
        promptSentHandler?.invoke(sessionId, promptTitle)
    }

    companion object {
        fun forProject(project: Project): DevEcoSessionActions = project.getService(DevEcoSessionActions::class.java)
    }
}
