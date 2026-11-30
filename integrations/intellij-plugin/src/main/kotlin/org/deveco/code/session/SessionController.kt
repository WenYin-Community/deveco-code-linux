package org.deveco.code.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import com.agentclientprotocol.model.*
import com.intellij.ide.SaveAndSyncHandler
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SessionStatusInfo
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.errorMessage
import org.deveco.code.util.resolveVirtualFileWithRefresh
import org.deveco.code.util.runInEdt
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.AcpSessionUpdate
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.command.SessionCommands
import org.deveco.code.session.SESSION_REFRESH_TOPIC
import org.deveco.code.session.SessionRefreshListener
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolChange
import org.deveco.code.session.model.conversation.collectTurnAgentText
import org.deveco.code.session.model.conversation.isTodoTool
import org.deveco.code.session.model.conversation.kind
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.newTurnBoundary
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.model.conversation.toolItemFrom
import org.deveco.code.session.model.conversation.publishToolBusEvent
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.model.SubagentDetailsState
import org.deveco.code.session.model.SubagentDetailsView
import org.deveco.code.session.model.SubagentTab
import org.deveco.code.session.model.LabeledChoice
import org.deveco.code.session.model.AttachmentItem
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.command.CommandKindInference
import org.deveco.code.session.model.command.SkillBody
import org.deveco.code.session.model.command.SkillExpansionIndex
import org.deveco.code.session.model.command.expandCommandTemplate
import org.deveco.code.session.model.command.hasShellSubstitution
import org.deveco.code.session.model.command.isSubtaskCommand
import org.deveco.code.session.model.command.slashCommandArgs
import org.deveco.code.session.model.command.slashCommandName
import org.deveco.code.session.model.interaction.ElicitationFieldItem
import org.deveco.code.session.model.interaction.ElicitationItem
import org.deveco.code.session.model.interaction.ElicitationOptionItem
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.PROVISIONAL_ERROR_ID_PREFIX
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.SnapshotPlan
import org.deveco.code.session.model.hasVisibleUserParts
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.replay.ConversationLoader
import org.deveco.code.session.replay.ConversationReplay
import org.deveco.code.session.configuration.SessionOptions
import org.deveco.code.session.interaction.ElicitationQuestions
import org.deveco.code.session.interaction.PermissionRequests
import org.deveco.code.session.interaction.SessionInteractionHost
import org.deveco.code.session.model.ChatSession
import org.deveco.code.session.lifecycle.SessionLifecycle
import org.deveco.code.session.reset.ConversationReset
import org.deveco.code.session.status.RetryNoticeListener
import org.deveco.code.session.stream.ConversationStream
import org.deveco.code.session.stream.ToolCallHost
import org.deveco.code.session.stream.ToolCallProjection
import org.deveco.code.session.tool.EditToolHandler
import org.deveco.code.session.tool.SubagentToolHandler
import org.deveco.code.session.tool.TodoDockHandler
import org.deveco.code.session.tool.TodoDockItem
import org.deveco.code.session.tool.TodoDockStatus
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.session.tool.editVfsRefresher
import org.deveco.code.session.tool.parseTodoDockItems
import org.deveco.code.session.turn.TurnEvent
import org.deveco.code.session.turn.CanonicalResultHandler
import org.deveco.code.session.turn.PromptRecovery
import org.deveco.code.session.turn.PromptTurn
import org.deveco.code.session.turn.TurnDurationListener
import org.deveco.code.session.turn.TurnEventListener
import org.deveco.code.session.turn.TurnStatusListener
import org.deveco.code.session.turn.TurnTitleListener
import org.deveco.code.session.turn.TurnWatchdog
import org.deveco.code.session.turn.TurnNoResponseListener
import org.deveco.code.session.turn.publishTurnEvent
import org.deveco.code.session.turn.subscribeTurnEvents
import org.deveco.code.session.update.SessionUpdateQueue
import org.deveco.code.session.update.SessionUpdateRouter
import org.deveco.code.session.ui.messages.SubagentState
import org.deveco.code.session.ui.messages.subagentStateOf
import org.deveco.code.session.ui.messages.subagentStatusLine
import org.deveco.code.session.ui.subagentModelMetaOf
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Timer

internal fun normalizeChildTitle(title: String): String = title.substringBefore(" (@").trim()

/**
 * Children available for relinking, keyed by normalized title, excluding ids
 * already claimed by cards whose metadata survived — same-named parallel
 * subagents must never share a child. Pure so the revisit logic is
 * unit-testable; stream order is preserved within each pool.
 */
internal fun reconcilePools(
    children: List<DevEcoHttpApi.ChildSessionInfo>,
    claimedIds: Set<String>,
): Map<String, MutableList<DevEcoHttpApi.ChildSessionInfo>> =
    children.asSequence()
        .filter { it.id !in claimedIds }
        .groupBy { normalizeChildTitle(it.title) }
        .mapValues { (_, group) -> group.toMutableList() }

@Suppress("TooManyFunctions")
internal class SessionController(
    initialSessionId: String,
    private val service: AcpClientService,
    private val modelStore: SessionModelStore,
    restoredState: SessionViewState?,
    internal val project: com.intellij.openapi.project.Project,
    private var onLoaded: (() -> Unit)?,
) {
    private val log = Logger.getInstance(SessionController::class.java)

    // Mutable session ID: replaced when editing a message creates a new backend session.
    // @Volatile: written on the EDT, read by ACP notification threads in the update listener.
    @Volatile
    internal var sessionId: String = initialSessionId

    // ------------------------------------------------------------------------------------
    // Shared constants / pure helpers. These have ZERO dependency on instance state so they
    // live in a companion. Putting them at file-level would pollute the package namespace.
    // ------------------------------------------------------------------------------------
    companion object {
        // Poll cadence for an open subagent transcript while its child is running.
        private const val SUBAGENT_DETAILS_POLL_MS = 3000

        // Matches queue position in backend messages: "position N of the queue"
        private val QUEUE_POSITION_REGEX = Regex("position\\s+(\\d+)\\s+of\\s+the\\s+queue", RegexOption.IGNORE_CASE)

        private const val MAX_PROMPT_HISTORY = 50
        private const val MAX_TITLE_LEN = 50

        // Builtin commands whose turn persists a user message replay emits no chunk
        // for (subtask part only); fallback for the subtask flag until the HTTP
        // command registry lands (the ACP update carries no subtask flag).
        private val BUILTIN_SUBTASK_COMMANDS = setOf("review", "analyze")

        // /debug arguments that only echo a state marker (the server persists a
        // debug-state part with no text, so replay emits no chunk for the turn).
        private val DEBUG_ECHO_ARGS = setOf("status", "clear")

        // Max bytes of a text attachment to inline verbatim; anything beyond gets a "[truncated N chars]" trailer.
        private const val MAX_INLINED_TEXT_BYTES = 60_000

        // Code snippet hybrid strategy: snippets <= this many lines are sent in full;
        // larger snippets emit a path + line-range reference so the model can read on demand.
        private const val CODE_PREVIEW_THRESHOLD_LINES = 500

        // Decode bytes as UTF-8. Invalid sequences become replacement chars; never throws.
        private fun decodeTextBytes(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)
    }

    internal val chatSession = ChatSession(
        id = initialSessionId,
        initialStatusText = MyMessageBundle.message("session.status.loading"),
    )
    internal val conversationThread get() = chatSession.conversation

    val expandedThoughts = mutableStateMapOf<String, Boolean>()
    val expandedTools = mutableStateMapOf<String, Boolean>()
    private val permissionRequests by lazy { PermissionRequests(sessionContext) }
    private val elicitationQuestions by lazy { ElicitationQuestions(sessionContext) }
    val questionInteractions get() = chatSession.conversation.questionInteractions
    fun permissionInteraction(id: String) = chatSession.conversation.permissionInteraction(id)
    fun selectPermissionOption(messageId: String, optionId: String) = enqueueSessionUiUpdate {
        permissionRequests.select(messageId, optionId)
    }
    fun submitQuestion(interactionId: String, answers: Map<String, List<String>>?) =
        enqueueSessionUiUpdate { elicitationQuestions.submit(interactionId, answers) }

    @Volatile
    var autoSendOnReady: String? = null

    /**
     * One-shot callback invoked on the EDT once the backend load completes, just before
     * [autoSendOnReady] so a caller can settle state ahead of the send. This is the only moment the
     * session's config options are known: a caller that wrote options before the tab opened — the
     * DevEco Studio bridge writes the mode before `session/load` can recompute it — needs it to sync
     * what the composer shows. Consumed once.
     */
    @Volatile
    var onReady: (() -> Unit)? = null

    init {
        chatSession.updateLifecycle { it.copy(hasAttachedEditor = true) }
        restoredState?.let {
            expandedThoughts.putAll(it.expandedThoughts)
            expandedTools.putAll(it.expandedTools)
        }
    }

    val lastDuration: Long get() = chatSession.turnTiming.lastDuration

    fun getPromptDuration(): Long = chatSession.turnTiming.currentDuration()

    val memoryLimitReached: Boolean get() = conversationThread.tokenUsage.memoryLimitReached

    var status: String
        get() = chatSession.status.statusText
        private set(value) {
            chatSession.status.statusChanged(value)
        }
    var ready: Boolean
        get() = chatSession.status.ready
        private set(value) {
            chatSession.status.updateReady(value)
        }
    val sendTick: Int get() = conversationThread.sendTick
    val responding: Boolean get() = conversationThread.isPrompting

    /**
     * A server-side turn is running that no client RPC started (a background
     * notice re-prompted this session). The composer offers stop for it; message
     * actions keep reading [responding], so they are unaffected.
     */
    var serverTurn: Boolean
        get() = chatSession.status.serverTurn
        private set(value) {
            chatSession.status.updateServerTurn(value)
        }

    /**
     * True from the first stop click until the turn settles in the UI. A large
     * attachment payload delays session/cancel by seconds (it queues behind the
     * prompt on the same stdio pipe), so the composer immediately dims and
     * disables the stop button, and repeat clicks do not re-send the cancel.
     */
    var stopping: Boolean
        get() = chatSession.status.stopping
        private set(value) {
            chatSession.status.updateStopping(value)
        }
    var todoDockItems: List<TodoDockItem>
        get() = chatSession.todoDockItems
        private set(value) {
            chatSession.todoDockItems = value
        }
    private val sessionOptions = SessionOptions(
        service = service,
        modelStore = modelStore,
        sessionId = { sessionId },
        isPrompting = { prompting },
        isReady = { ready },
        isHeadless = { detached },
        isDisposed = { disposed },
        setStatus = { status = it },
        settleStatus = {
            status = if (responding) MyMessageBundle.message("session.status.responding")
            else MyMessageBundle.message("session.status.connected")
        },
        reportError = { key, cause ->
            addSystemMessage(MyMessageBundle.message("session.message.system"), error(key, cause))
        },
        dispatchUi = ::enqueueSessionUiUpdate,
        log = log,
    )
    val models get() = sessionOptions.models
    val selectedModel get() = sessionOptions.selectedModel
    val modes get() = sessionOptions.modes
    val selectedMode get() = sessionOptions.selectedMode
    private val sessionUpdateQueue = SessionUpdateQueue(
        isDisposed = { disposed },
        reportFailure = { message, error -> log.error("$message, sessionId=$sessionId", error) },
    )
    private val sessionContext by lazy {
        SessionContext(
            chatSession = chatSession,
            project = project,
            acp = service,
            sessionOptions = sessionOptions,
            sessionCommands = sessionCommands,
            sessionUpdateQueue = sessionUpdateQueue,
            runOnUi = ::enqueueSessionUiUpdate,
            onPermissionToolCall = ::capturePermissionToolCall,
        )
    }
    /**
     * Navigate prompt history. `direction < 0` = older (Up arrow), `direction > 0` = newer
     * (Down arrow). Returns the entry at the target position, or `null` if we should
     * show an empty draft (i.e. we've exhausted the history in that direction).
     */
    fun navigateHistory(direction: Int): Prompt? {
        return chatSession.promptHistory.navigate(direction)
    }

    fun resetHistoryIndex() {
        chatSession.promptHistory.resetNavigation()
    }

    private val prompting get() = chatSession.prompting

    /**
     * Non-null while the backend is retrying (queue waiting, 429 concurrent-
     * connection, etc.); carries the human-readable message from the
     * structured `session.status` retry event. The composer shows a non-
     * blocking notice bar above the input while this is non-null.
     * Cleared on idle transitions, prompt start/end, and session/update.
     */
    var retryNotice: String?
        get() = chatSession.status.retryNotice
        private set(value) {
            chatSession.status.updateRetryNotice(value)
        }
    private val stopped get() = conversationThread.isStopped
    @Volatile
    private var disposed = false
    // Compose state: the position-restore effect watches it so a load attempt that
    // ends without ready can release the restoringPosition mute (which would
    // otherwise block follow-tail forever). Also read on the EDT by the session
    // update router.
    var sessionLoading: Boolean
        get() = chatSession.status.sessionLoading
        private set(value) {
            chatSession.status.updateSessionLoading(value)
        }
    // Monotonic: set once the backend load completes successfully, never reset (a turn in
    // flight or clearConversation() leaves it true). The registry only caches controllers
    // that reached this, so a load that failed after retries is disposed on release instead
    // of being served stale — reopening the tab then rebuilds and retries the load.
    @Volatile
    private var loadSucceeded = false
    // Headless mode: the editor closed while a turn is in flight; the registry keeps
    // this controller alive so the response keeps streaming and persisting.
    internal val detached: Boolean get() = chatSession.lifecycle.isHeadless
    private val listener: (AcpSessionUpdate) -> Unit = { update -> sessionUpdateRouter.accept(update) }
    private val editTracker = ToolEditTracker(sessionId, project.basePath ?: "")
    private val sessionModulesDisposable = Disposer.newDisposable("DevEco session modules $sessionId")
    private val toolCallHost = object : ToolCallHost {
        override fun currentSessionId() = sessionId
        override fun replay() = sessionLoading
        override fun activityId() = conversationThread.interactionActivityId()
        override fun publish(event: ToolBusEvent) = project.messageBus.publishToolBusEvent(event)
        override fun dispatchUi(action: () -> Unit) = enqueueSessionUiUpdate(action)
    }
    private val toolCallProjection = ToolCallProjection(
        conversation = conversationThread,
        host = toolCallHost,
        onApplied = ::onToolApplied,
        log = log,
    )
    private val editToolHandler = EditToolHandler(
        messageBus = project.messageBus,
        currentSessionId = { sessionId },
        refreshFiles = editVfsRefresher(project),
        workingDirectory = project.basePath ?: "",
        disposable = sessionModulesDisposable,
        editTracker = editTracker,
        onFileEdits = { itemId, edits -> conversationThread.setFileEdits(itemId, edits) },
    )
    private val subagentToolHandler = SubagentToolHandler(
        messageBus = project.messageBus,
        service = service,
        chatSession = chatSession,
        currentSessionId = { sessionId },
        disposable = sessionModulesDisposable,
        updateUi = ::enqueueSessionUiUpdate,
        onToolExpanded = { id, expanded ->
            expandedTools[id] = expanded
            expandedThoughts[id] = expanded
        },
        noteSubagentDispatch = { parent, child -> service.noteSubagentDispatch(parent, child) },
    )
    private val backgroundSettledHandler = subagentToolHandler::onBackgroundSettled
    private val todoDockHandler = TodoDockHandler(
        messageBus = project.messageBus,
        chatSession = chatSession,
        disposable = sessionModulesDisposable,
    )
    private val sessionCommands: SessionCommands = SessionCommands(
        project = project,
        service = service,
        sessionId = { sessionId },
        onRefreshed = {
            enqueueSessionUiUpdate { sessionCommands.restoreSkillExpansionsInMessages(conversationThread) }
        },
        log = log,
    )
    val commands get() = sessionCommands.commands
    private val promptTurn: PromptTurn = PromptTurn(sessionContext, log)
    private val conversationReplay = ConversationReplay()
    private val conversationStream = ConversationStream(
        chatSession = chatSession,
        replay = conversationReplay,
        onDebugModeChanged = sessionCommands::setDebugModeActive,
        onThoughtExpansionChanged = { id, expanded -> expandedThoughts[id] = expanded },
    )
    private val conversationLoader = ConversationLoader(
        context = sessionContext,
        replay = conversationReplay,
        applySnapshotUi = ::applySnapshotUi,
        resetActiveStreamIds = conversationStream::resetActiveStreamIds,
        log = log,
        enqueueSessionUiUpdate = ::enqueueSessionUiUpdate,
        isDisposed = { disposed },
        resetTurnState = {
            promptTurn.releaseStopping()
            conversationThread.resetTurnState()
            sessionCommands.resetDebugMode()
        },
        resetActiveMessage = conversationStream::resetActiveAssistantMessage,
        consumeOnLoaded = { onLoaded.also { onLoaded = null } },
        consumeOnReady = { onReady.also { onReady = null } },
        consumeAutoSendOnReady = { autoSendOnReady.also { autoSendOnReady = null } },
        sendPrompt = ::sendPrompt,
        restoreCommands = ::refreshCommands,
        markLoadSucceeded = { loadSucceeded = true },
        restoreEditedFiles = {
            editToolHandler.applySessionDiffs(
                diffProvider = { service.sessionDiff(sessionId) },
                items = conversationThread.items().toList(),
                applyOnUi = ::enqueueSessionUiUpdate,
            )
        },
        onLoadFinished = { succeeded -> sessionLifecycle.onLoadFinished(succeeded) },
        applyUsage = { usage ->
            conversationThread.tokenUsage.restore(usage.first, usage.second, usage.third)
        },
        reportLoadFailure = { failure ->
            addSystemMessage(
                MyMessageBundle.message("session.message.system"),
                error("session.error.load", failure),
            )
        },
        reconcileBackgroundCards = subagentToolHandler::reconcileActiveCards,
        restoreSkillExpansion = sessionCommands::restoreSkillExpansionText,
        mergeBackgroundNotification = subagentToolHandler::mergeNotification,
    )
    private val conversationReset = ConversationReset(
        chatSession = chatSession,
        clearConversationThread = { conversationThread.restore(emptyList()) },
        cancelPermissionRequests = permissionRequests::cancelPending,
        cancelElicitationQuestions = elicitationQuestions::cancelPending,
        clearTokenUsage = {
            conversationThread.tokenUsage.clear()
        },
        stopPromptWatchdog = {},
        resetConversationLoader = {
            conversationLoader.onConversationCleared()
        },
        resetSessionStatus = chatSession.status::resetConversation,
    )
    private val messageBusConnection = project.messageBus.connect()
    private val permissionHandler = permissionRequests.handler
    private val elicitationHandler = elicitationQuestions.handler

    private val runningListener: () -> Unit = {
        project.runInEdt {
            serverTurn = service.hasServerTurn(sessionId)
            // A stopped server-driven turn never passes through the local
            // onDone; release the stopping state once it disappears. Local
            // turns settle through onDone instead (responding still true here).
            if (!serverTurn && !responding) stopping = false
        }
    }

    fun start() {
        // Idempotent: re-attached headless controllers are already started.
        if (chatSession.lifecycle.isStarted) return
        sessionLifecycle.start()
        service.addSessionListener(listener)
        service.addPermissionHandler(permissionHandler)
        service.addElicitationHandler(elicitationHandler)
        service.addBackgroundSettledHandler(backgroundSettledHandler)
        service.addOnRunningChanged(runningListener)
        serverTurn = service.hasServerTurn(sessionId)
        sessionOptions.start()
        messageBusConnection.subscribe(SESSION_REFRESH_TOPIC, SessionRefreshListener {
            // A headless cached controller has no UI to update; skip the backend-hitting
            // skill/catalog refresh and catch up in markAttached when it is shown again.
            if (detached) return@SessionRefreshListener
            refreshCommands()
            sessionOptions.refreshModels()
        })
        ApplicationManager.getApplication().executeOnPooledThread { loadSession() }
    }

    fun stopSession() {
        promptTurn.stop()
        // 清空当前会话待处理的授权请求
        permissionRequests.cancelPending()
        elicitationQuestions.cancelPending()
    }

    /** True while a prompt round-trip is in flight (sendPrompt). */
    internal val isTurnActive: Boolean
        get() = prompting

    /** True once [start] has run; a headless-reused controller is already started. */
    internal val isStarted: Boolean
        get() = chatSession.lifecycle.isStarted

    /** True once a backend load completed successfully; the registry caches only these. */
    internal val isLoaded: Boolean
        get() = loadSucceeded

    /** The session's editor was (re)opened: leave headless mode. */
    internal fun markAttached() {
        val reattached = detached
        sessionLifecycle.attach()
        // While headless we skipped SESSION_REFRESH_TOPIC refreshes and the global-model
        // preference write (no UI to show them, and they hit the backend for a session nobody
        // is viewing). Catch up now so the `/` list, model dropdown and model choice are current.
        if (reattached) {
            refreshCommands()
            sessionOptions.refreshModels()
            sessionOptions.applyGlobalModelPreference()
        }
        // claimRoute takes the backend monitor; never on the EDT (editor open path).
        ApplicationManager.getApplication().executeOnPooledThread { service.claimSession(sessionId) }
        elicitationQuestions.recover()
    }

    /** The editor closed while a turn is in flight: stay headless until [onTurnFinished] fires. */
    internal fun markDetached(onTurnFinished: () -> Unit) {
        sessionLifecycle.detach(onTurnFinished)
    }

    private fun cancelPendingTodos() {
        todoDockHandler.cancelInProgress()
    }

    fun refreshCommands() {
        sessionCommands.refresh()
    }

    fun sendPrompt(text: String): Boolean {
        val draft = chatSession.draft
        val previousText = draft.text
        draft.text = text
        return try {
            sendPrompt(draft)
        } finally {
            draft.text = previousText
        }
    }

    fun sendPrompt(draft: PromptDraft = chatSession.draft): Boolean {
        val pending = chatSession.pendingPromptDraft
        return if (pending != null) {
            chatSession.pendingPromptDraft = null
            promptTurn.submitPending(pending, draft)
        } else {
            promptTurn.submit(draft)
        }
    }

    fun sendPendingPromptDraft(draft: PromptDraft = chatSession.draft): Boolean {
        val pending = chatSession.pendingPromptDraft ?: return false
        chatSession.pendingPromptDraft = null
        return promptTurn.submitPending(pending, draft)
    }

    fun clearConversation() {
        enqueueSessionUiUpdate {
            conversationReset.clear()
            expandedThoughts.clear()
            expandedTools.clear()
            conversationStream.resetActiveStreamIds()
        }
    }

    // addAttachment / removeAttachment are called directly from Compose onClick callbacks (EDT) so
    // there's no value in routing through updateUi -> invokeLater. SnapshotStateList mutations are
    // legal from any thread but these are effectively "always EDT" entry points, so they stay as
    // direct mutations —not wrapped in anything.
    fun clearFileReferences() = chatSession.draft.clearFileReferences()

    /**
     * Adds a file reference to a running session (e.g., when reusing an existing
     * session tab via "Jump to DevEco Code"). Multiple references accumulate
     * instead of overwriting each other.
     */
    fun addFileReference(ref: FileReference) = chatSession.draft.addFileReference(ref)

    fun openFileAtLine(path: String, line: Int) = sessionContext.openFileAtLine(path, line)

    fun removeAttachment(index: Int) = chatSession.draft.removeAttachmentAt(index)

    fun selectModel(id: String) {
        sessionOptions.selectModel(id)
    }

    fun addCustomModel(id: String, name: String) {
        // No-op for the dropdown — the backend config (updated via HTTP API
        // in Settings) is the single source of truth. SESSION_REFRESH_TOPIC
        // → refreshModels() picks up the new model via set_config_option.
        log.debug("Custom model update: $id ($name)")
    }

    fun selectMode(id: String) {
        sessionOptions.selectMode(id)
    }

    /**
     * Mirrors a mode an external writer already landed on the backend into the selector.
     * `session/set_mode` does not push `current_mode_update` — only the plan_enter/plan_exit
     * tools do (`packages/opencode/src/acp/event.ts`, `syncMode`) — so without this the
     * selector would keep showing the mode the user left it in even though the backend
     * already switched. Idempotent by design: the write it fires carries the value the
     * external writer just landed, and a no-op while the mode list is unloaded.
     */
    fun mirrorModeSelection(mode: String?) {
        sessionOptions.mirrorModeSelection(mode)
    }

    fun dispose() {
        disposed = true
        stopSubagentDetailsPolling()
        sessionLifecycle.dispose()
        messageBusConnection.disconnect()
        service.removeSessionListener(listener)
        service.removePermissionHandler(permissionHandler)
        service.removeElicitationHandler(elicitationHandler)
        service.removeBackgroundSettledHandler(backgroundSettledHandler)
        service.removeOnRunningChanged(runningListener)
        sessionOptions.dispose()
        Disposer.dispose(sessionModulesDisposable)
        // Intentionally NOT calling service.unloadSession(sessionId) here.
        // Closing the ACP session holder while the backend still has pending
        // session/update notifications causes "Session not found" errors in the
        // ACP Client.getOrCreateSessionHolder. The session holder is lightweight
        // and is cleaned up when the ACP client disconnects or the session is
        // explicitly deleted.
        permissionRequests.cancelPending()
        elicitationQuestions.cancelPending()
    }

    private fun loadSession() {
        conversationLoader.loadSession()
    }

    private val sessionLifecycle = SessionLifecycle(
        context = sessionContext,
        onToolEvent = toolCallProjection::onToolBusEvent,
        log = log,
    )
    private val retryNoticeListener = RetryNoticeListener(
        chatSession = chatSession,
        runEdt = { action -> project.runInEdt { action() } },
        project = project,
        acp = service,
        onIdle = {
            if (chatSession.snapshotDirty) conversationLoader.refreshSnapshot("idle")
        },
    )
    private val turnEventConnection = project.messageBus.connect(sessionModulesDisposable)
    private val promptRecovery: PromptRecovery = PromptRecovery(
        context = sessionContext,
        connection = turnEventConnection,
        markInterrupted = { notBeforeMs ->
            conversationThread.markLastAgentInterrupted(notBeforeMs)
        },
        log = log,
    ).also { sessionContext.promptRecovery = it }
    private val turnStatusListener = TurnStatusListener(sessionContext, turnEventConnection)
    private val turnTitleListener = TurnTitleListener(
        context = sessionContext,
        promptSent = { sid, title ->
            DevEcoSessionActions.forProject(project).promptSent(sid, title)
        },
        connection = turnEventConnection,
    )
    private val turnDurationListener = TurnDurationListener(sessionContext, turnEventConnection)
    private val turnLifecycleListener = object : TurnEventListener {
        init {
            turnEventConnection.subscribeTurnEvents(this)
        }

        override fun onTurnEvent(event: TurnEvent) {
            if (event.sessionId != sessionId) return
            when (event) {
                is TurnEvent.Started -> {
                    conversationStream.resetActiveStreamIds()
                }

                is TurnEvent.Settled -> {
                    if (event.refined) return
                    sessionOptions.flushDeferredRefresh()
                    sessionOptions.applyGlobalModelPreference()
                    if (event.result == ActivityResult.Completed) {
                        conversationThread.applyCanonicalTurnResult(
                            activityId = event.activityId,
                            result = event.result,
                            completedAt = null,
                        )
                    }
                    if (chatSession.snapshotDirty) conversationLoader.refreshSnapshot("turn-dirty")
                }
            }
        }
    }

    private val sessionUpdateQueue = SessionUpdateQueue(
        isDisposed = { disposed },
        reportFailure = { message, error -> log.error("$message, sessionId=$sessionId", error) },
    )
    private val sessionUpdateRouter = SessionUpdateRouter(
        sessionId = { sessionId },
        queue = sessionUpdateQueue,
        onLiveTurnEvent = ::handleLiveTurnEvent,
        isSessionLoading = { sessionLoading },
        isPrompting = { prompting },
        isServerTurn = { serverTurn },
        isStopped = { stopped },
        finishThought = ::finishThought,
        onAgentMessage = ::handleAgentMessage,
        onUserMessage = ::handleUserMessage,
        onThought = ::handleThought,
        onToolCall = ::handleToolUpdate,
        applyCurrentMode = { modeId ->
            selectedMode = modes.firstOrNull { it.id == modeId }
        },
        updateConfigOptions = { options -> updateConfigOptions(options) },
        acceptAvailableCommands = ::applyAvailableCommands,
        handleUsageUpdate = ::handleUsageUpdate,
        reportOrderingWarning = { message -> log.warn(message) },
        onOutOfWindowMessage = ::requestLateMessageTimelineRefresh,
        log = log,
    )

    private fun enqueueSessionUiUpdate(action: () -> Unit) {
        sessionUpdateQueue.enqueue(action)
    }

    private fun onSessionUpdate(notification: AcpSessionUpdate) {
        sessionUpdateRouter.accept(notification)
    }

    // Turn events flowing while a stop is pending prove the cancel lost the
    // pipe-order race: the prompt is now admitted, so re-send the cancel behind
    // it and release the stop feedback.
    private fun handleLiveTurnEvent() {
        if (stopRequested && stopping && responding) {
            stopping = false
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching { service.cancelSession(sessionId) }
                    .onFailure { log.warn("Cancel re-send on live turn events failed, sessionId=$sessionId", it) }
            }
        }
        // A live event means the backend resumed normal operation (queue
        // resolved or 429 retry recovered), so stale notices no longer apply.
        if (retryNotice != null) {
            retryNotice = null
        }
    }

    private fun handleAgentMessage(update: SessionUpdate.AgentMessageChunk) {
        anonymousUserReplay.reset()
        // ACP mirrors terminal session.error into an agent_message_chunk. Its
        // text is the same human-readable message the TUI renders. Normal
        // chunks fall through. The messageId shape selects attribution: live
        // failures use "error-<eventId>" and keep last-agent semantics, while
        // replayed failures carry the server message id that owns the error.
        val msgId = update.messageId?.value
        val chunkMeta = update._meta as? JsonObject
        val errorMeta = chunkMeta?.get("error") as? JsonObject
        // Sticky /debug markers ride the same mirror as agent chunks. They are
        // status lines, not model output, so render them as SYSTEM markers.
        val debugStateMeta = chunkMeta?.get("debugState") as? JsonObject
        val text = (update.content as? ContentBlock.Text)?.text
        when {
            debugStateMeta != null -> appendDebugStateMarker(debugStateMeta, text)

            errorMeta != null && !text.isNullOrEmpty() -> {
                if (msgId != null && !msgId.startsWith("error-")) {
                    markAgentError(msgId, text)
                } else {
                    markLastAgentWithError(text)
                }
            }

            else -> (update.content as? ContentBlock.Text)?.let {
                appendAgent(msgId ?: "streaming-agent", it.text)
            }
        }
    }

    private fun handleUserMessage(update: SessionUpdate.UserMessageChunk) {
        activeAssistantMessageId = null
        val textContent = update.content as? ContentBlock.Text
        val internalOnly = textContent != null && isAssistantAudience(textContent)
        // Internal notifications must be processed even mid-turn, otherwise
        // background cards keep spinning until the next reload.
        if (prompting && !internalOnly) return

        SessionStorage.markInteracted(project, sessionId)
        val msgId = update.messageId?.value
        // Identified user messages, internal-only notifications, and non-text
        // chunks end the anonymous text run; only visible null-id text extends it.
        anonymousUserReplay.endRun(msgId, internalOnly, textContent != null)
        if (textContent != null) {
            val existing = anonymousUserReplay.extendTarget(msgId, internalOnly)
                ?.let { id -> messages.firstOrNull { it.id == id } as? ConversationItem.User }
            if (existing != null) {
                replaceMessage(existing.withAppendedText(textContent.text))
                return
            }
            val isFirstChunk = msgId == null || !replayMessageIdToIndex.containsKey(msgId)
            val userMsgIdx = if (isFirstChunk) {
                val idx = if (internalOnly) -1 else replayUserMsgCount++
                if (msgId != null) replayMessageIdToIndex[msgId] = idx
                idx
            } else {
                replayMessageIdToIndex[msgId]!!
            }
            val origText = replayOrigTexts[userMsgIdx]
            // Only the first chunk of a messageId creates a message. Later text
            // and non-text chunks are merged through that same message.
            if (!isFirstChunk) return

            // Saved typed text wins; skill reverse-matching only rescues turns
            // that no local decoration covers.
            val displayText = origText
                ?: restoreSkillExpansion(textContent.text)
                ?: textContent.text
            val fileRefs = replayFileRefs[userMsgIdx] ?: emptyList()
            val attachments = replayAttachments[userMsgIdx] ?: emptyList()
            val item = appendUserMessageNow(
                displayText,
                attachments,
                fileRefs,
                internalOnly = internalOnly,
                sourceMessageId = msgId,
            )
            if (msgId == null && !internalOnly) anonymousUserReplay.started(item.id)
            if (internalOnly) {
                // Wire text is authoritative; replay index mappings can skew.
                mergeBackgroundNotification(textContent.text)
                return
            }
            saveToHistory(displayText, attachments, fileRefs)
            return
        }

        // Non-text content chunks need a message when their messageId first
        // appears so image, resource, and resource-link chips remain visible.
        if (msgId == null || msgId == replayLastNonTextMsgId || replayMessageIdToIndex.containsKey(msgId)) return
        replayLastNonTextMsgId = msgId
        val userMsgIdx = replayUserMsgCount++
        replayMessageIdToIndex[msgId] = userMsgIdx
        val displayText = replayOrigTexts[userMsgIdx] ?: ""
        val fileRefs = replayFileRefs[userMsgIdx] ?: emptyList()
        val attachments = replayAttachments[userMsgIdx] ?: emptyList()
        appendUserMessageNow(
            displayText,
            attachments,
            fileRefs,
            sourceMessageId = msgId,
        )
        saveToHistory(displayText, attachments, fileRefs)
    }

    private fun handleThought(update: SessionUpdate.AgentThoughtChunk) {
        anonymousUserReplay.reset()
        (update.content as? ContentBlock.Text)?.let {
            appendThought(update.messageId?.value, it.text)
        }
    }

    private fun handleToolUpdate(update: SessionUpdate) {
        anonymousUserReplay.reset()
        when (update) {
            is SessionUpdate.ToolCall -> updateTool(
                ToolUpdate(
                    update.toolCallId.value,
                    update.title,
                    update.kind,
                    update.status,
                    update.content,
                    update.rawInput,
                    update.rawOutput,
                    update.locations,
                    update._meta as? JsonObject,
                ),
            )

            is SessionUpdate.ToolCallUpdate -> updateTool(
                ToolUpdate(
                    update.toolCallId.value,
                    update.title,
                    update.kind,
                    update.status,
                    update.content,
                    update.rawInput,
                    update.rawOutput,
                    update.locations,
                    update._meta as? JsonObject,
                ),
            )

            else -> Unit
        }
    }

    private fun handleUsageUpdate(used: Long, size: Long) {
        if (used == 0L && usedTokens > 0L) {
            log.warn("handleUsageUpdate: rejecting used=0 overwrite, prior usedTokens=$usedTokens preserved, size=$size, sessionId=$sessionId")
            if (size > 0L) totalTokens = size
            return
        }
        log.info("UsageUpdate received: used=$used, size=$size, customLimit=$customTokenLimit, effectiveTotal=$effectiveTotalTokens")
        usedTokens = used
        totalTokens = size
        tokenUsageStore.saveUsage(sessionId, used, size)
        val effectiveTotal = effectiveTotalTokens
        if (effectiveTotal <= 0 || used <= 0) return
        val ratio = used.toDouble() / effectiveTotal.toDouble()

        if (ratio >= 1.0) {
            if (!memoryLimitReached) {
                memoryLimitReached = true
                log.info("Memory limit reached: used=$used, effectiveTotal=$effectiveTotal, ratio=$ratio")
            }
        } else if (memoryLimitReached) {
            memoryLimitReached = false
            log.info("Memory limit cleared: used=$used, effectiveTotal=$effectiveTotal, ratio=$ratio")
        }
    }

    private fun appendAgent(id: String, chunk: String) {
        activeAssistantMessageId = id
        val userCount = messages.count { it is ConversationItem.User && !it.internalOnly }
        val interrupted = replayComplete && !prompting &&
            (userCount - 1) in replayInterruptedIndices &&
            userCount > 0
        val appended = conversationThread.appendAgentChunk(
            id = id,
            chunk = chunk,
            replayComplete = replayComplete,
            isPrompting = prompting,
            isLoading = sessionLoading,
        )
        (conversationThread.message(id) as? ConversationItem.Assistant.Text)?.let { agent ->
            if (appended) {
                agent.sourceMessageId = id
                if (interrupted) {
                    agent.setState(org.deveco.code.session.model.conversation.AssistantContentState.Interrupted())
                }
            }
        }
    }

    // One answer is split into several AGENT items whenever a tool call separates the
    // streamed text (each text block carries its own messageId). Copy needs the turn's
    // answer re-joined across those segments without crossing the next logical turn.
    fun turnAgentText(item: ConversationItem): String = collectTurnAgentText(messages, item)

    private fun appendThought(messageId: String?, chunk: String) {
        // Merge by backend message id (namespaced: the AGENT item reuses the raw id), so
        // EDT queueing delays and controller rebuilds cannot split one reasoning stream.
        val sourceMessageId = messageId ?: activeAssistantMessageId
        val (thought, created) = conversationThread.appendThoughtChunk(messageId, chunk)
        thought.sourceMessageId = thought.sourceMessageId ?: sourceMessageId
        if (created) {
            expandedThoughts[thought.id] = true
        }
        activeThoughtId = thought.id
    }

    // Runs inside the same EDT drain as appendThought, so the reset stays ordered.
    private fun finishThought() {
        conversationThread.finishThought()?.let { thought ->
            thought.setExpanded(false)
            expandedThoughts[thought.id] = false
        }
        activeThoughtId = null
    }

    private fun toolPath(tool: ToolItem): String? =
        AcpToolInputParser.readOutputPath(tool.rawOutput())
            ?: tool.locations().firstOrNull()?.path?.takeIf { it.isNotBlank() }
            ?: AcpToolInputParser.readPath(tool.rawInput())

    private fun updateTool(update: ToolUpdate) {
        val (id, title, kind, status, content, rawInput, rawOutput, locations, meta) = update
        val itemId = "tool-$id"
        val previous = messages.firstOrNull { it.id == itemId }
        val previousTool = previous as? ToolItem
        val effectiveRawOutput = rawOutput ?: previousTool?.rawOutput()
        // The status stream identifies children only; the dispatch update is
        // where the child→parent edge becomes known. Later updates may carry a
        // rawOutput without the dispatch metadata, so fall back to the previous.
        val backgroundChild = AcpToolInputParser.backgroundJobId(rawOutput)
            ?: AcpToolInputParser.backgroundJobId(previousTool?.rawOutput())
        if (backgroundChild != null) {
            (AcpToolInputParser.backgroundParentId(rawOutput)
                ?: AcpToolInputParser.backgroundParentId(previousTool?.rawOutput()))
                ?.let { service.noteSubagentDispatch(it, backgroundChild) }
        }
        val outputText = toolOutput(content, rawOutput, kind ?: previousTool?.kind(), title) ?: previous?.text.orEmpty()
        // A completion notification is the terminal truth for a background card:
        // later updates still carry the dispatch-time "running" receipt (or a
        // forwarded child progress line with a literal in_progress) and would
        // otherwise spin the card back up and clobber the merged body.
        val merged = previousTool?.backgroundMerged == true
        // Background task calls complete at dispatch with a "running" receipt; keep
        // them running until the completion notification merges the terminal state.
        val toolStatus = when {
            merged -> previousTool?.status() ?: status
            status == ToolCallStatus.COMPLETED &&
                kind == ToolKind.THINK &&
                backgroundChild != null &&
                AcpToolInputParser.parseTaskWrapper(outputText)?.state == "running" -> ToolCallStatus.IN_PROGRESS
            else -> status
        }
        if (merged && status != null && status != previousTool?.status()) {
            log.debug("updateTool: ignoring late $status update for merged background card id=$id")
        }
        val displayText = if (merged) previous?.text.orEmpty() else outputText
        // THINK cards are backed by a subagent child session. Its id arrives in
        // rawOutput metadata (running updates on upgraded backends, completed
        // and error always) or in the <task id> wrapper text; every other kind
        // simply never carries one.
        val childSessionId = if ((kind ?: previousTool?.kind()) == ToolKind.THINK) {
            AcpToolInputParser.childSessionId(effectiveRawOutput)
                ?: AcpToolInputParser.parseTaskWrapper(displayText)?.id
                ?: AcpToolInputParser.childSessionId(previousTool?.rawOutput())
        } else {
            AcpToolInputParser.childSessionId(previousTool?.rawOutput())
        }
        val readRange = AcpToolInputParser.readRange(rawInput)
        val path = AcpToolInputParser.readOutputPath(rawOutput)
            ?: locations?.firstOrNull()?.path
            ?: AcpToolInputParser.readPath(rawInput)
            ?: previousTool?.let(::toolPath)
        val running = toolStatus == null ||
            toolStatus == ToolCallStatus.PENDING ||
            toolStatus == ToolCallStatus.IN_PROGRESS

        // Compute per-file +A/-D edits. Snapshots are captured while the tool is
        // still running so the "always allow" path (no permission request) is
        // covered; on completion the snapshot is diffed against disk for a real
        // count. Protocol-provided counts take precedence when present.
        var parsedEdits = editTracker.parseEdits(kind, content, rawInput, rawOutput, locations)
        when {
            toolStatus == ToolCallStatus.FAILED -> editTracker.discard(id)
            toolStatus == ToolCallStatus.COMPLETED && parsedEdits.isNotEmpty() -> {
                val precise = editTracker.protocolCountsPrecise(rawOutput, content, rawInput)
                parsedEdits = editTracker.resolve(id, parsedEdits, precise)
            }
            running && kind == ToolKind.EDIT && parsedEdits.isNotEmpty() ->
                editTracker.capture(id, parsedEdits)
        }
        if (parsedEdits.isEmpty()) {
            val previousEdits = (previous as? ConversationItem.Assistant.ToolItem.FileMutation)?.fileEdits.orEmpty()
            parsedEdits = previousEdits.map {
                ToolEditTracker.FileEdit(it.path, it.additions, it.deletions)
            }
        }

        // The agent process wrote these files outside the IDE; nudge the VFS so the
        // project view and file icons catch up without waiting for the file watcher.
        // Skipped during history replay — those edits are old and already on disk.
        if (!sessionLoading && toolStatus == ToolCallStatus.COMPLETED &&
            (kind == ToolKind.EDIT || kind == ToolKind.DELETE)
        ) {
            refreshEditedFilesInVfs(parsedEdits.map { it.path } + listOfNotNull(path))
        }

        // A finished bash run (e.g. an hvigor build) leaves new artifacts and changed
        // sources on disk that fsnotifier may have missed under heavy IO; schedule the
        // platform save-and-sync refresh so the project tree and analysis converge
        // without waiting for frame activation or a manual Synchronize.
        if (!sessionLoading && toolStatus == ToolCallStatus.COMPLETED &&
            previousTool?.status() != ToolCallStatus.COMPLETED &&
            (kind ?: previousTool?.kind()) == ToolKind.EXECUTE
        ) {
            SaveAndSyncHandler.getInstance().scheduleRefresh()
        }

// The backend's error/abort update drops the persisted title and falls
        // back to the bare tool name ("task"); keep the description an earlier
        // update already carried so a stopped subagent does not rename to "task".
        val incomingTitle = title?.takeIf { it.isNotBlank() }
        val effectiveTitle = if (
            incomingTitle != null &&
            incomingTitle.equals("task", ignoreCase = true) &&
            (kind ?: previousTool?.kind()) == ToolKind.THINK &&
            !previousTool?.displayTitle().isNullOrBlank()
        ) {
            previousTool?.displayTitle()
        } else {
            incomingTitle
        }
        val native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId(id),
            title = effectiveTitle
                ?: kind?.name?.lowercase()?.replace('_', ' ')
                ?: previousTool?.native?.title
                ?: MyMessageBundle.message("session.tool.call"),
            kind = kind ?: previousTool?.kind(),
            status = toolStatus,
            content = if (merged && displayText.isNotBlank()) {
                listOf(ToolCallContent.Content(ContentBlock.Text(displayText)))
            } else {
                content?.takeIf { it.isNotEmpty() } ?: previousTool?.content().orEmpty()
            },
            locations = locations?.takeIf { it.isNotEmpty() } ?: previousTool?.locations().orEmpty(),
            rawInput = rawInput as? JsonElement ?: previousTool?.rawInput(),
            rawOutput = effectiveRawOutput as? JsonElement ?: previousTool?.rawOutput(),
            _meta = meta ?: previousTool?.native?._meta,
        )
        val item = toolItemFrom(native).apply {
            sourceMessageId = previous?.sourceMessageId ?: activeAssistantMessageId
            if (this is ConversationItem.Assistant.ToolItem.FileMutation) {
                setFileEdits(
                    parsedEdits.map {
                        org.deveco.code.session.tool.ToolEditTracker.FileEdit(it.path, it.additions, it.deletions)
                    },
                )
            }
        }
        // Error/abort updates replace rawOutput and drop the metadata the card
        // used to track its child session; keep the id and the model in the
        // side tables so the details entry and the model row survive the
        // transition (see subagentChildId/subagentModelDisplay).
        childSessionId?.let {
            childSessionByItemId[item.id] = it
            val model = subagentModelMetaOf(effectiveRawOutput)
                ?: previousTool?.rawOutput()?.let(::subagentModelMetaOf)
            if (model != null) childModelByItemId[item.id] = model
        }
        val existed = previous != null
        val transitionedToFailure = toolStatus == ToolCallStatus.FAILED &&
            previousTool?.status() != ToolCallStatus.FAILED
        if (!existed) {
            appendMessage(item)
            // Tools default to collapsed; the user can expand manually to inspect output.
            expandedTools[item.id] = toolStatus == ToolCallStatus.FAILED
        } else {
            replaceMessage(item)
            if (transitionedToFailure) expandedTools[item.id] = true
            // Preserve the user's current expand/collapse state on updates — including
            // late background merges — so streaming parts never auto-flip a tool card.
        }
        if (isTodoTool(item)) {
            val parsed = normalizeTodoStatuses(parseTodoDockItems(item.rawInput(), item.id))
            if (parsed.isNotEmpty()) {
                // Explicit todowrite is the highest priority; every inference
                // overlay resets (sections 10/13).
                todoDockItems = parsed
                todoInferBaseline = parsed
                todoInferredCompleted = mutableSetOf()
                todoInferredActive = -1
            }
        } else if (todoInferBaseline.isNotEmpty()) {
            if (toolStatus == ToolCallStatus.COMPLETED) {
                val matchedIdx = tryInferTodoCompletion(
                    kind, path, item.native.title, item.text,
                    todoInferBaseline, todoInferredCompleted,
                )
                if (matchedIdx != null) {
                    todoInferredCompleted.add(matchedIdx)
                    if (todoInferredActive == matchedIdx) todoInferredActive = -1
                }
            }
            rebuildTodoDock(path)
        }
    }

    /**
     * Sections 10-14: single place rebuilding the dock from the baseline.
     * Priority: explicit in_progress (normalized, at most one) > completion
     * inference (applied first) > activity inference (cursor + ambiguity) >
     * sequential frontier fallback. The frontier spins the first pending item
     * after the last completed one only when at least one item already
     * finished, so a fresh all-pending baseline stays still.
     */
    private fun rebuildTodoDock(toolPath: String?) {
        if (todoInferBaseline.isEmpty()) return
        var items = todoInferBaseline.mapIndexed { idx, base ->
            if (idx in todoInferredCompleted) base.copy(status = TodoDockStatus.COMPLETED) else base
        }
        if (items.none { it.status == TodoDockStatus.IN_PROGRESS }) {
            val active = inferTodoActivity(toolPath, items)
            if (active != null) {
                items = active
            } else {
                val lastCompleted = items.indexOfLast { it.status == TodoDockStatus.COMPLETED }
                val frontier = if (lastCompleted >= 0) {
                    (lastCompleted + 1 until items.size).firstOrNull { items[it].status == TodoDockStatus.PENDING } ?: -1
                } else {
                    -1
                }
                if (frontier >= 0) {
                    items = items.mapIndexed { idx, item ->
                        if (idx == frontier) item.copy(status = TodoDockStatus.IN_PROGRESS) else item
                    }
                }
            }
        }
        todoInferredActive = items.indexOfFirst { it.status == TodoDockStatus.IN_PROGRESS }
        todoDockItems = items
    }

    private fun toolOutput(
        content: List<ToolCallContent>?,
        rawOutput: Any?,
        kind: ToolKind?,
        title: String?,
    ): String? {
        val rendered = content.orEmpty().mapNotNull { block ->
            when (block) {
                is ToolCallContent.Content -> when (val value = block.content) {
                    is ContentBlock.Text -> value.text
                    else -> value?.toString()
                }
                is ToolCallContent.Diff -> buildString {
                    append(block.path)
                    block.newText.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
                }
                is ToolCallContent.Terminal -> block.terminalId
            }
        }.filter { it.isNotBlank() }.joinToString("\n\n").takeIf { it.isNotBlank() }
        // Output is shown exactly as the tool printed it unless the call is one of
        // the whitelisted path listings. Command output must never be reinterpreted:
        // JSON arrays such as `devecocli docs search --format json` are real output,
        // not file listings, and extracting one field per element would silently
        // drop the rest of every result. Titles outside the whitelist are never
        // parsed, so an unknown tool that prints `[{"title": …}]` stays verbatim.
        if (kind == ToolKind.EXECUTE || !isPathListingTool(title)) return rendered
        // Handle JSON text in content (e.g. list_directory_tree returns JSON array as text)
        if (rendered != null) {
            val trimmed = rendered.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                val jsonRendered = renderJsonOutput(trimmed)
                if (jsonRendered != null) return jsonRendered
            }
            return rendered
        }
        // Handle structured JSON output in rawOutput
        val jsonRendered = renderJsonOutput(rawOutput)
        if (jsonRendered != null) return jsonRendered
        return rawOutput?.toString()?.takeUnless { it == "{}" }
    }

    /**
     * Renders the JSON path listing of a whitelisted tool (see
     * [PATH_LISTING_TOOL_TITLES]) into plain text.
     *
     * Handles JsonArray of file-entry objects (e.g. from list_directory_tree) by
     * extracting path-like fields from each element — including nested `children` —
     * and joining them with newlines so that FileTreeParser.parseFilePaths() can
     * consume the result.
     */
    private fun renderJsonOutput(rawOutput: Any?): String? {
        val array: JsonArray = when (rawOutput) {
            is JsonArray -> rawOutput
            is List<*> -> {
                val objects = rawOutput.filterIsInstance<JsonObject>()
                if (objects.isEmpty()) return null
                JsonArray(objects)
            }
            is String -> {
                // Try to parse JSON string
                val trimmed = rawOutput.trim()
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    try {
                        Json.parseToJsonElement(trimmed) as? JsonArray ?: return null
                    } catch (e: Exception) {
                        return null
                    }
                } else {
                    return null
                }
            }
            else -> return null
        }
        if (array.isEmpty()) return null
        // Keys that typically hold a file path in directory-listing tool responses.
        val pathKeys = listOf("path", "name", "file", "file_path", "filePath")
        val lines = array.flatMap { extractPathsFromElement(it, pathKeys) }
        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /**
     * Recursively extracts path-like fields from a JSON element and its nested
     * `children` array. This handles tree-structured directory listings where
     * folders contain child entries.
     */
    private fun extractPathsFromElement(element: JsonElement, pathKeys: List<String>): List<String> {
        if (element !is JsonObject) return listOf(element.toString())
        val result = mutableListOf<String>()
        // Extract current node's path
        for (key in pathKeys) {
            val value = element[key]
            if (value is JsonPrimitive) {
                val text = value.contentOrNull
                if (!text.isNullOrBlank()) {
                    result.add(text)
                    break
                }
            }
        }
        // Fallback: use the first string-typed value in the object.
        if (result.isEmpty()) {
            element.entries.firstOrNull { it.value is JsonPrimitive && (it.value as JsonPrimitive).contentOrNull?.isNotBlank() == true }
                ?.let { (it.value as JsonPrimitive).contentOrNull }
                ?.let { result.add(it) }
        }
        // Recursively extract children paths
        val children = element["children"]
        if (children is JsonArray) {
            for (child in children) {
                result.addAll(extractPathsFromElement(child, pathKeys))
            }
        }
        return result
    }

    private fun updateConfigOptions(options: List<SessionConfigOption>?, isNewSession: Boolean = false) {
        val selects = options.orEmpty().filterIsInstance<SessionConfigOption.Select>()
        updateModels(selects, isNewSession)
        // Only apply from a snapshot that still describes the selected model.
        // When updateModels scheduled a model write, the snapshot belongs to
        // the previous model; writeModelAndApplyDefault applies the new
        // model's default from that write's response instead.
        if (snapshotModelMatchesSelection(selects)) applyDefaultEffort(selects, isNewSession)
        updateModes(selects)
    }

    // Thin wrapper over the pure ModelPreferenceResolver: resolves a stored
    // preference against this session's filtered list, and applies the
    // silent storage-format upgrade for legacy bare names (uniqueness is
    // judged against the FULL catalog, not this session's view). See
    // ModelPreferenceResolver for the matching rules and their caveats.
    private fun resolveStoredModel(stored: String?): ModelChoice? {
        val result = ModelPreferenceResolver.resolve(stored, models, modelStore.catalogModelIds())
        result.upgradeTo?.let { modelStore.upgradeGlobalModelIdSilently(it) }
        return result.choice
    }

    private fun updateModels(selects: List<SessionConfigOption.Select>, isNewSession: Boolean = false) {
        val (option, choices) = findSelectOption(selects, "model") {
            val value = it.value.value
            val slashIdx = value.indexOf('/')
            val providerId = if (slashIdx >= 0) value.substring(0, slashIdx) else ""
            val modelId = if (slashIdx >= 0) value.substring(slashIdx + 1) else value
            ModelChoice(value, it.name, providerId, modelId)
        } ?: run {
            log.debug("updateModels: model Select not found in configOptions, selects=${selects.map { it.id.value }}")
            return
        }
        modelConfigId = option.id.value
        backendModels = choices
        log.debug("updateModels: sessionId=$sessionId backendModels=${choices.size} ids=${choices.map { it.id }}")
        rebuildRawModels()
        val plan = planModelSelection(
            models = models,
            backendModelId = option.currentValue.value,
            rememberedModelId = viewStateStore.get(sessionId)?.selectedModelId,
            manuallySelected = modelStore.wasManuallySelected(sessionId),
            globalModelId = modelStore.getGlobalModelId(),
            globalConfigured = modelStore.isGlobalModelConfigured(),
            catalogModelIds = modelStore.catalogModelIds(),
            catalogEverFed = modelStore.catalogEverFed(),
            currentSelectedModelId = selectedModel?.id,
        )
        plan.defaultGlobalModelId?.let { modelStore.setGlobalModelId(it) }
        plan.storedPreferenceUpgradeTo?.let(modelStore::upgradeGlobalModelIdSilently)
        if (plan.clearGlobalPreference) modelStore.setGlobalModelId(null)
        selectedModel = plan.selectedModelId?.let { id -> models.firstOrNull { it.id == id } }
        val chosen = selectedModel ?: return
        if (plan.correctedInvalidPick) {
            // Repoint the remembered pick at the replacement so reloads stop
            // retrying the deleted model.
            viewStateStore.update(sessionId) { existing ->
                (existing ?: SessionViewState.initial()).copy(selectedModelId = chosen.id)
            }
        }
        plan.backendWrite?.let { write ->
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    // Re-read the flag here: it can change while this write waits in the pool.
                    if (modelStore.wasManuallySelected(sessionId) && !plan.correctedInvalidPick && !write.manualReassert) {
                        return@executeOnPooledThread
                    }
                    modelConfigId?.let { writeModelAndApplyDefault(it, write.modelId) }
                } catch (e: Exception) {
                    log.warn("updateModels: setSessionConfigOption failed", e)
                    if (!write.manualReassert) modelStore.setGlobalModelId(null)
                }
            }
        }
    }

    private fun updateModes(selects: List<SessionConfigOption.Select>) {
        val (option, choices) = findSelectOption(selects, "mode") { ModeChoice(it.value.value, it.name) } ?: return
        modes = choices
        selectedMode = choices.firstOrNull { it.id == option.currentValue.value }
    }

    private fun snapshotModelMatchesSelection(selects: List<SessionConfigOption.Select>): Boolean {
        val selected = selectedModel ?: return false
        if (models.none { it.id == selected.id }) return false
        val model = selects.firstOrNull {
            it.category?.value.equals("model", true) || it.id.value.equals("model", true)
        } ?: return false
        return model.currentValue.value == selected.id
    }

    /** Writes the model and applies the default effort from the returned
     * config options. Every model-selection path shares this so none can
     * forget the default, and the effort write always uses the options that
     * belong to the model that was just applied. Call from a pooled thread. */
    private fun writeModelAndApplyDefault(configId: String, modelId: String): List<SessionConfigOption> {
        val options = service.setSessionConfigOption(sessionId, configId, modelId)
        ApplicationManager.getApplication().invokeLater {
            if (!disposed) applyDefaultEffort(options.filterIsInstance<SessionConfigOption.Select>())
        }
        return options
    }

    /** Applies the cloud-declared default effort ACP forwards via `_meta`.
     * There is no effort selector: this only keeps a fresh session on the
     * provider's default instead of ACP's first-tier fallback. */
    private fun applyDefaultEffort(selects: List<SessionConfigOption.Select>, isNewSession: Boolean = false) {
        val (option, choices) = findSelectOption(selects, "effort") { it.value.value } ?: return
        val target = defaultEffortToApply(
            choices,
            option.currentValue.value,
            forwardedDefaultEffort(option._meta),
            isNewSession,
        ) ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { service.setSessionConfigOption(sessionId, option.id.value, target) }
                .onFailure { log.warn("applyDefaultEffort: failed to apply $target", it) }
        }
    }

    private fun <T> findSelectOption(
        selects: List<SessionConfigOption.Select>,
        key: String,
        map: (SessionConfigSelectOption) -> T,
    ): Pair<SessionConfigOption.Select, List<T>>? {
        val option = selects.firstOrNull {
            it.category?.value.equals(key, true) || it.id.value.equals(key, true)
        } ?: return null
        return option to option.selectChoices().map(map)
    }

    private fun sourceOf(meta: kotlinx.serialization.json.JsonElement?): String? =
        (meta as? kotlinx.serialization.json.JsonObject)
            ?.get("source")?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.contentOrNull

    private fun SessionConfigOption.Select.selectChoices(): List<SessionConfigSelectOption> =
        when (val values = options) {
            is SessionConfigSelectOptions.Flat -> values.options
            is SessionConfigSelectOptions.Grouped -> values.groups.flatMap { it.options }
        }

    private suspend fun onPermissionRequest(request: RequestPermissionRequest): RequestPermissionResponse? {
        if (request.sessionId.value != sessionId || disposed) return null
        // Headless (editor closed mid-turn): the permission card renders into Compose
        // state (messages + permissionChoices) that persists in this controller even
        // with no UI observing it. updateUi posts via invokeLater and only skips when
        // disposed, so the state is set while detached and surfaces automatically when
        // the editor re-attaches and the Compose tree read it. awaitCancellable
        // suspends the coroutine (no thread parked) until the user responds or until
        // stopSession/dispose cancels it. This lets concurrent sessions continue
        // running while their tabs are not focused.
        if (detached) {
            log.info("Permission request while headless, suspending for re-attach: ${request.toolCall.title}")
        }
        val toolTitle = request.toolCall.title ?: "unknown"
        log.debug("Permission request: tool=$toolTitle, mode=${permissionMode.label}, options=${request.options.size}")
        // Snapshot files at permission time as a backup for the always-allow path.
        editTracker.captureFromPermission(
            request.toolCall.toolCallId.value,
            request.toolCall.kind,
            request.toolCall.content,
            request.toolCall.rawInput,
            request.toolCall.rawOutput,
            request.toolCall.locations,
        )

        // AUTO mode: auto-approve all tool calls
        if (permissionMode == PermissionMode.AUTO && request.options.isNotEmpty()) {
            return handleAutoPermission(request, toolTitle)
        }

        // RECOMMENDED and SANDBOX: show permission prompt (user configured settings)
        if (request.options.isEmpty()) {
            log.debug("No permission options available for $toolTitle, cancelling")
            return cancelledPermission()
        }

        log.debug("Showing permission prompt (${permissionMode.label}): $toolTitle")
        val result = CompletableFuture<RequestPermissionResponse>()
        synchronized(pendingPermissions) { pendingPermissions += result }

        val messageId = "permission-${System.nanoTime()}"
        // Check if this is a sensitive permission request (contains upload/network keywords)
        val isSensitive = request.toolCall.title?.contains("RAG", ignoreCase = true) == true ||
            request.toolCall.title?.contains("云端", ignoreCase = true) == true ||
            request.toolCall.title?.contains("上传", ignoreCase = true) == true

        // The backend ships the ask target (path/command/url) in toolCall.rawInput and
        // locations; surface it so the user authorizes a concrete action, not a rule id.
        val label = permissionLabel(toolTitle)
        val detail = permissionDetail(request)
        val requestTitle = when {
            isSensitive && label != null -> MyMessageBundle.message("session.permission.request.action.warning.title", label)
            isSensitive -> MyMessageBundle.message("session.permission.request.warning.title", toolTitle)
            label != null -> MyMessageBundle.message("session.permission.request.action.title", label)
            else -> MyMessageBundle.message("session.permission.request.title", toolTitle)
        }

        updateUi {
            val message = ConversationItem.system(
                id = messageId,
                title = requestTitle,
                text = detail,
            )
            appendMessage(message)
            permissionChoices[messageId] = buildPermissionChoices(
                request,
                toolTitle,
                label,
                permissionAlwaysScope(toolTitle, request.toolCall),
                result,
                messageId,
            )
        }
        return try {
            result.awaitCancellable()
        } finally {
            permissionChoices.remove(messageId)
            synchronized(pendingPermissions) { pendingPermissions.remove(result) }
        }
    }

    private fun handleAutoPermission(request: RequestPermissionRequest, toolTitle: String): RequestPermissionResponse {
        val firstOption = request.options.first()
        log.debug("Auto-approved (${permissionMode.label}): $toolTitle -> ${firstOption.name}")
        return RequestPermissionResponse(
            RequestPermissionOutcome.Selected(firstOption.optionId),
        )
    }

    private fun buildPermissionChoices(
        request: RequestPermissionRequest,
        toolTitle: String,
        actionLabel: String?,
        alwaysScope: String?,
        result: CompletableFuture<RequestPermissionResponse>,
        messageId: String,
    ): List<PermissionChoice> {
        return request.options.map { option ->
            val displayName = translatePermissionOption(option.name)
            val isReject = option.name.equals("Reject", ignoreCase = true)
            PermissionChoice(displayName) {
                permissionChoices.remove(messageId)
                if (isReject) {
                    // Mark as denied for UI display
                    deniedPermissions[messageId] = true
                    // Update the message title to show denied
                    val deniedTitle = if (actionLabel != null) {
                        MyMessageBundle.message("session.permission.denied.action.title", actionLabel)
                    } else {
                        MyMessageBundle.message("session.permission.denied.title", toolTitle)
                    }
                    updateUi {
                        val updatedMessage = messages.firstOrNull { it.id == messageId } as? ConversationItem.System
                        if (updatedMessage != null) {
                            replaceMessage(updatedMessage.copy(title = deniedTitle))
                        }
                    }
                    log.debug("User rejected: $toolTitle (${permissionMode.label})")
                    result.complete(RequestPermissionResponse(RequestPermissionOutcome.Cancelled))
                } else {
                    // Store the permission result for success card display
                    permissionResults[messageId] = displayName
                    // Update the message title to show success
                    val successTitle = if (actionLabel != null) {
                        MyMessageBundle.message("session.permission.success.action.title", actionLabel, displayName)
                    } else {
                        MyMessageBundle.message("session.permission.success.title", toolTitle, displayName)
                    }
                    // "Always allow" persists a per-target rule; say what it covers so a
                    // later ask for another target does not read as the same ask repeating.
                    val scope = alwaysScope.takeIf { option.name == "Always allow" }
                    updateUi {
                        val updatedMessage = messages.firstOrNull { it.id == messageId } as? ConversationItem.System
                        if (updatedMessage != null) {
                            replaceMessage(updatedMessage.copy(
                                title = successTitle,
                                text = scope ?: updatedMessage.text,
                            ))
                        }
                    }
                    log.debug("User approved: $toolTitle -> ${option.name} (${permissionMode.label})")
                    result.complete(
                        RequestPermissionResponse(
                            RequestPermissionOutcome.Selected(option.optionId),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Localized action noun for known permission ids so card titles read as actions
     * ("该操作需要访问外部目录") instead of embedding the raw rule id. Unknown ids fall
     * back to the generic title carrying the id verbatim.
     */
    private fun permissionLabel(permissionId: String): String? {
        if (permissionId !in permissionLabelIds) return null
        return MyMessageBundle.message("session.permission.label.$permissionId")
    }

    /**
     * Ask target lines (path/command/url) for the permission card, extracted from the
     * toolCall the backend already sends: rawInput metadata (flattening a nested
     * "input" object the way the TUI does) plus locations. Mirrors the TUI mapping in
     * packages/opencode/src/cli/cmd/run/permission.shared.ts.
     */
    private fun permissionDetail(request: RequestPermissionRequest): String {
        val permissionId = request.toolCall.title ?: return ""
        val meta = permissionMetadata(request.toolCall.rawInput)
        fun field(key: String): String? =
            (meta?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val keys = when (permissionId.lowercase()) {
            "external_directory" -> listOf("parentDir", "filepath")
            "bash", "shell" -> listOf("command")
            "edit", "write", "apply_patch", "read" -> listOf("filepath", "filePath")
            "webfetch" -> listOf("url")
            "grep", "glob" -> listOf("path", "pattern")
            else -> listOf("command", "filepath", "filePath", "path", "url", "parentDir")
        }
        val targets = keys.mapNotNull { field(it) }.distinct()
        val locations = request.toolCall.locations?.mapNotNull { it.path.takeIf(String::isNotBlank) } ?: emptyList()
        val lines = (targets + locations.filterNot { loc -> targets.any { it.contains(loc) || loc.contains(it) } })
            .distinct()
            .take(3)
        if (lines.isEmpty()) return ""
        val scoped = permissionId == "external_directory" &&
            request.options.any { it.name == "Always allow" }
        if (!scoped) return lines.joinToString("\n")
        return (lines + MyMessageBundle.message("session.permission.always.hint.external_directory")).joinToString("\n")
    }

    /**
     * What an "Always allow" reply persists for external_directory (the backend stores
     * the parent-directory glob it asked with); null for permissions whose stored
     * pattern the ACP request does not let us derive.
     */
    private fun permissionAlwaysScope(permissionId: String, toolCall: SessionUpdate.ToolCallUpdate): String? {
        if (permissionId != "external_directory") return null
        val meta = permissionMetadata(toolCall.rawInput)
        fun field(key: String): String? =
            (meta?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val dir = field("parentDir") ?: field("filepath") ?: return null
        val separator = if (dir.contains('\\')) "\\" else "/"
        return MyMessageBundle.message(
            "session.permission.always.scope.external_directory",
            dir.trimEnd('\\', '/') + separator + "*",
        )
    }

    private fun permissionMetadata(rawInput: Any?): JsonObject? {
        val raw = rawInput as? JsonObject ?: return null
        val nested = raw["input"] as? JsonObject ?: return raw
        return JsonObject(raw + nested)
    }

    /**
     * Translates permission option names using the i18n bundle.
     */
    private fun translatePermissionOption(name: String): String {
        val key = when (name) {
            "Allow once" -> "permission.option.allow_once"
            "Always allow" -> "permission.option.always_allow"
            "Reject" -> "permission.option.reject"
            else -> return name
        }
        return MyMessageBundle.message(key)
    }

    // Synthetic server-side injections (e.g. background task notifications) are
    // tagged audience=[assistant]; the ACP contract keeps them out of the user view.
    private fun isAssistantAudience(content: ContentBlock.Text): Boolean {
        val audience = content.annotations?.audience ?: return false
        return audience.isNotEmpty() && Role.USER !in audience
    }

    // Sticky /debug turns persist a debug-state part as their only durable
    // record — the typed text is synthetic (enter) or absent (status/clear) —
    // and ACP mirrors it as an agent chunk tagged _meta.debugState so the turn
    // stays visible across reloads (packages/opencode/src/acp/event.ts). Render
    // it as a SYSTEM status line, matching the TUI's DebugStatePartView; the
    // chunk text is the server's English fallback, the localized line is
    // rebuilt from the meta. Markers must NOT touch replayUserMsgCount: the
    // saving side keys decorations per replayable user message and /debug
    // turns are index-free there (savesReplayableSlashText).
    private fun appendDebugStateMarker(meta: JsonObject, fallbackText: String?) {
        val state = (meta["state"] as? JsonPrimitive)?.contentOrNull
        val condition = (meta["condition"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        // The TUI prints the typed command as a muted line above the status line
        // (DebugStatePartView renders part.command); the card title carries it here,
        // so a reopened transcript still shows what was typed for the turn.
        val command = (meta["command"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        // The marker is the server's own statement of the sticky-debug state;
        // keep the send path's bare-/debug classification in step with it.
        when (state) {
            "set", "status" -> debugModeActive = true

            "cleared", "none" -> debugModeActive = false
        }
        val active = state == "set" || state == "status"
        val text = when {
            active && condition.isNotEmpty() -> MyMessageBundle.message("session.debug.state.active", condition)
            active -> MyMessageBundle.message("session.debug.state.active.empty")
            state == "cleared" && condition.isNotEmpty() -> MyMessageBundle.message("session.debug.state.cleared", condition)
            state == "cleared" -> MyMessageBundle.message("session.debug.state.cleared.empty")
            state == "none" -> MyMessageBundle.message("session.debug.state.none")
            else -> fallbackText ?: return
        }
        val title = command.ifEmpty { MyMessageBundle.message("session.debug.state.title") }
        appendSystemMessageNow(title, text)
    }

    // Fold a background completion notification into its task card: the wrapper's
    // id is the child session id carried in the card's rawOutput metadata.
    private fun mergeBackgroundNotification(text: String) {
        val wrapper = AcpToolInputParser.parseTaskWrapper(text) ?: return
        // A running wrapper is the dispatch receipt, not a terminal notice; the
        // card is already kept running for it by updateTool.
        if (wrapper.state == "running") return
        mergeBackgroundCard(wrapper.id, wrapper.body, wrapper.state)
    }

    // The backend only replays the completion notice, never pushes it live, so
    // the status stream reports the child leaving the busy set instead and the
    // body is read back from the child session.
    private val backgroundSettledHandler: (String, String, String?) -> Unit = { childSessionId, state, finalText ->
        mergeBackgroundCard(childSessionId, finalText, state)
    }

    // After an abort the backend defers a settled task's completion notice to
    // the next user prompt, so a restarted IDE replays only the dispatch
    // "running" receipt. Ask the backend once which still-running background
    // cards actually finished; busy ones keep spinning until the stream settles.
    private fun reconcileBackgroundCards() {
        val stale = messages
            .filterIsInstance<ToolItem>()
            .filter {
                it.kind() == ToolKind.THINK &&
                    !it.backgroundMerged &&
                    (it.status() == ToolCallStatus.PENDING || it.status() == ToolCallStatus.IN_PROGRESS)
            }
            .mapNotNull { AcpToolInputParser.backgroundJobId(it.rawOutput()) }
            .toSet()
        if (stale.isNotEmpty()) service.reconcileBackgroundCards(stale)
    }

    private fun mergeBackgroundCard(id: String, body: String?, state: String) {
        updateUi {
            // Resumed tasks reuse the same jobId, so prefer a still-running card
            // over an earlier terminal card carrying the same id.
            val matches = messages.indices.filter {
                val item = messages[it] as? ToolItem
                item?.kind() == ToolKind.THINK &&
                    AcpToolInputParser.backgroundJobId(item.rawOutput()) == id
            }
            val index = matches.firstOrNull {
                val item = messages[it] as? ToolItem
                item?.status() == ToolCallStatus.PENDING ||
                    item?.status() == ToolCallStatus.IN_PROGRESS
            } ?: matches.lastOrNull() ?: return@updateUi
            val terminal = if (state == "completed") ToolCallStatus.COMPLETED else ToolCallStatus.FAILED
            (messages[index] as? ToolItem)?.apply {
                native = native.copy(
                    status = terminal,
                    content = body
                        ?.takeIf { it.isNotBlank() }
                        ?.let { listOf(ToolCallContent.Content(ContentBlock.Text(it))) }
                        ?: native.content,
                )
                setEnvelope(backgroundMerged = true)
            }
            log.info(
                "mergeBackgroundCard: id=$id state=$state matches=${matches.size} " +
                    "index=$index card=${messages[index].id}",
            )
            // The dispatch receipt auto-expanded this card while it stayed "running";
            // collapse it again now that the completion notification merged the
            // terminal state, so finished background cards do not stay open.
            val mergedId = messages[index].id
            expandedTools[mergedId] = false
            expandedThoughts[mergedId] = false
        }
    }

    private fun addSystemMessage(title: String, text: String) = updateUi {
        appendSystemMessageNow(title, text)
    }

    private fun completeLastAgentMessage() {
        completeLastAgentMessageNow()
    }

    private fun ensureCompletedAgentPlaceholder() {
        val placeholder = ConversationItem.agent(
            id = "AGENT-${System.nanoTime()}",
            text = "",
            state = org.deveco.code.session.model.conversation.AssistantContentState.Completed,
        )
        appendMessage(placeholder)
    }

    private fun completeLastAgentMessageNow(): Boolean {
        val lastAgentIndex = messages.indexOfLast {
            it is ConversationItem.Assistant.Text && !it.isComplete
        }
        if (lastAgentIndex >= 0) {
            val updated = messages[lastAgentIndex] as? ConversationItem.Assistant.Text ?: return false
            updated.setState(org.deveco.code.session.model.conversation.AssistantContentState.Completed)
            conversationThread.moveMessageToEnd(updated.id)
            return true
        }
        return false
    }

    // User messages replay emits no user chunk for own no local USER row, so they
    // must not occupy an ordinal when reconciling replayed bubbles against server
    // messages: subtask-part-only, compaction-part-only, and /debug status|clear
    // marker-only (debug-state part without any text part). Sticky /debug enter
    // turns carry a synthetic text part next to the marker and replay into an
    // internal-only USER row, so they stay in the sequence.
    private fun DevEcoHttpApi.SessionMessageTime.replayInvisibleUser(): Boolean =
        hasSubtaskPart || hasCompactionPart || (hasDebugStatePart && !hasTextPart)

    /**
     * HTTP is the authority for durable messages. ACP still drives live streaming, then this
     * snapshot replaces all server-backed items at load/idle boundaries so a reopened session
     * and a completed live turn project through the same error, tool and ordering rules.
     *
     * The pipeline is fetch (pooled) → capture UI state (EDT) → project/merge (pooled) →
     * commit (EDT): hashing and rendering a full snapshot are O(session) and must not run on
     * the EDT. [prefetched] reuses an already-fetched snapshot (the post-replay "load"
     * reconciliation shares restoreReplayedMessageTimes' request) instead of fetching again.
     */
    private fun refreshSessionTimeline(
        reason: String,
        prefetched: List<DevEcoHttpApi.SessionMessageTime>? = null,
        coalesceLateMessage: Boolean = false,
    ) {
        val targetSession = sessionId
        val epoch = timelineEpoch.get()
        if (!snapshotRefreshInFlight.compareAndSet(false, true)) {
            if (coalesceLateMessage) pendingLateMessageRefresh = true
            log.debug("Skipping duplicate session snapshot refresh ($reason): another refresh is in flight")
            return
        }
        val request = snapshotRequestSequence.incrementAndGet()
        latestSnapshotRequest.set(request)
        ApplicationManager.getApplication().executeOnPooledThread {
            val snapshot = prefetched
                ?: runCatching { service.sessionMessages(targetSession) }
                    .onFailure { log.debug("Session snapshot refresh failed ($reason)", it) }
                    .getOrNull()
            if (snapshot.isNullOrEmpty()) {
                finishTimelineRefresh()
                return@executeOnPooledThread
            }
            val signature = Triple(targetSession, snapshot.size, snapshot.hashCode())
            if (signature == lastAppliedSnapshotSignature) {
                log.debug("Skipping unchanged durable session snapshot ($reason): messages=${snapshot.size}, sessionId=$targetSession")
                finishTimelineRefresh()
                return@executeOnPooledThread
            }
            enqueueSessionUiUpdate {
                if (snapshotRequestStale(targetSession, epoch, request)) {
                    finishTimelineRefresh()
                    return@enqueueSessionUiUpdate
                }
                // Only the mutable transcript is read on the EDT; projection runs pooled.
                val previousItems = messages.toList()
                ApplicationManager.getApplication().executeOnPooledThread {
                    val plan = try {
                        planSessionSnapshot(snapshot, previousItems)
                    } catch (t: Throwable) {
                        finishTimelineRefresh()
                        throw t
                    }
                    enqueueSessionUiUpdate {
                        try {
                            if (!snapshotRequestStale(targetSession, epoch, request) &&
                                signature != lastAppliedSnapshotSignature
                            ) {
                                commitSessionSnapshot(reason, signature, snapshot.size, plan.first, plan.second)
                            }
                        } finally {
                            finishTimelineRefresh()
                        }
                    }
                }
            }
        }
    }

    private fun requestLateMessageTimelineRefresh() {
        pendingLateMessageRefresh = true
        if (snapshotRefreshInFlight.get()) return
        pendingLateMessageRefresh = false
        refreshSessionTimeline("out-of-window-message", coalesceLateMessage = true)
    }

    private fun finishTimelineRefresh() {
        snapshotRefreshInFlight.set(false)
        if (!pendingLateMessageRefresh) return
        pendingLateMessageRefresh = false
        refreshSessionTimeline("out-of-window-message", coalesceLateMessage = true)
    }

    private fun snapshotRequestStale(targetSession: String, epoch: Long, request: Long): Boolean =
        disposed ||
            sessionId != targetSession ||
            timelineEpoch.get() != epoch ||
            latestSnapshotRequest.get() != request

    /** Pure snapshot projection + local-row merge; runs on a pooled thread. */
    private fun planSessionSnapshot(
        snapshot: List<DevEcoHttpApi.SessionMessageTime>,
        previousItems: List<ConversationItem>,
    ): Pair<List<ConversationItem>, List<ConversationItem>> {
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
        val canonical = renderSessionSnapshot(
            snapshot = snapshot,
            localUsers = currentVisibleUsers,
            originalTexts = replayOrigTexts,
            fileReferences = replayFileRefs,
            attachments = replayAttachments,
            previousItems = previousItems,
        )
        // Turn markers and compaction dividers are deliberately not carried over as
        // local rows: the snapshot re-projects them from the persisted subtask/
        // compaction/debug-state user messages, and keeping the live copies would
        // show every marker twice after the live→snapshot handover.
        // A local row whose durable source is already projected must not be kept
        // as an extra: it would render the same prompt twice under two ids.
        val localExtras = currentVisibleUsers.filter { user ->
            user.sourceMessageId == null || user.sourceMessageId !in serverVisibleUserIds
        } +
            currentInternalUsers.filter { user ->
                user.sourceMessageId == null || user.sourceMessageId !in serverInternalUserIds
            } +
            snapshotLocalSystemRows(previousItems)
        return canonical to mergeSnapshotItems(canonical, previousItems, localExtras)
    }

    /** Applies a planned snapshot to UI state; runs on the EDT. */
    private fun commitSessionSnapshot(
        reason: String,
        signature: Triple<String, Int, Int>,
        snapshotSize: Int,
        canonical: List<ConversationItem>,
        merged: List<ConversationItem>,
    ) {
        lastAppliedSnapshotSignature = signature

        replaceAllMessages(merged)
        activeThoughtId = null
        activeAssistantMessageId = null

        canonical.filter {
            (it as? ToolItem)?.status() == ToolCallStatus.FAILED
        }.forEach {
            if (it.id !in expandedTools) expandedTools[it.id] = true
        }

        val todo = canonical.asReversed().firstOrNull {
            isTodoTool(it) && parseTodoDockItems(it.toolCall()?.rawInput(), it.id).isNotEmpty()
        }
        if (todo != null) {
            val parsed = normalizeTodoStatuses(parseTodoDockItems(todo.toolCall()?.rawInput(), todo.id))
            todoDockItems = parsed
            todoInferBaseline = parsed
            todoInferredCompleted = mutableSetOf()
            todoInferredActive = -1
        }
        log.info("Applied durable session snapshot ($reason): messages=$snapshotSize, sessionId=$sessionId")
        reconcileMissingChildSessions()
    }

    /**
     * Error/abort part states drop their metadata, so replayed cancelled THINK
     * cards lose the child-session link and their details entry dies. The child
     * rows survive server-side: match them back by title (the " (@… subagent)"
     * suffix stripped) and dispatch order, and pick up each child's own model
     * for the card's model row while at it.
     */
    private fun reconcileMissingChildSessions() {
        if (messages.none { it.toolCall()?.kind() == ToolKind.THINK && subagentChildId(it) == null }) return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || detached || project.isDisposed) return@executeOnPooledThread
            val children = runCatching { service.sessionChildren(sessionId) }
                .onFailure { log.debug("sessionChildren failed for $sessionId", it) }
                .getOrDefault(emptyList())
            if (children.isEmpty()) return@executeOnPooledThread
            updateUi {
                val missing = messages.filter { it.toolCall()?.kind() == ToolKind.THINK && subagentChildId(it) == null }
                if (missing.isEmpty()) return@updateUi
                // Children already claimed by cards whose metadata survived must
                // not be re-assigned: without this, two same-named parallel
                // subagents (one still linked, one missing) would both end up on
                // the same child.
                val claimed = messages.mapNotNullTo(mutableSetOf()) { subagentChildId(it) }
                val pools = reconcilePools(children, claimed)
                for ((title, cards) in missing.groupBy { subagentCardTitle(it) }) {
                    val pool = pools[normalizeChildTitle(title)] ?: continue
                    for (card in cards) {
                        val child = pool.removeFirstOrNull() ?: continue
                        childSessionByItemId[card.id] = child.id
                        child.modelId?.takeIf { it.isNotBlank() }?.let { modelId ->
                            childModelByItemId[card.id] = child.providerId.orEmpty() to modelId
                        }
                    }
                }
            }
        }
    }

    /**
     * Child session id of a THINK card: rawOutput metadata first (running
     * updates on upgraded backends, completed/error always), then the title
     * "(@ <id>)" suffix (dispatch receipts), then the reconcile side table
     * for replayed cards whose error/abort part dropped the metadata.
     */
    internal fun subagentChildId(item: ConversationItem): String? {
        val tool = item.toolCall() ?: return null
        return AcpToolInputParser.childSessionId(tool.rawOutput())
            ?: AcpToolInputParser.parseTaskWrapper(item.text)?.id
            ?: childSessionByItemId[item.id]
    }

    private val childSessionByItemId = mutableMapOf<String, String>()

    /**
     * Terminal error of a loaded child transcript: the task tool can complete
     * while the subagent's own last message errored (provider rate limit,
     * session errors), so a trailing ERROR entry overrides the card's
     * completed status inside the details pane.
     */
    fun subagentTranscriptError(state: SubagentDetailsState): String? {
        val last = state.entries.lastOrNull() ?: return null
        return if (last.kind == DevEcoHttpApi.TranscriptKind.ERROR) last.text.takeIf { it.isNotBlank() } else null
    }

    /** End time from the transcript's last message stamp (0 when unknown). */
    fun subagentTranscriptEndedAt(state: SubagentDetailsState): Long {
        val last = state.entries.lastOrNull() ?: return 0L
        return last.completedAt.takeIf { it > 0 } ?: last.createdAt
    }

    /**
     * Display state of a THINK card inside the pane: the tool status, overridden
     * to FAILED when a cached transcript ends on an error. Cards whose transcript
     * was never fetched keep the tool status (no extra HTTP per card).
     */
    fun subagentDisplayState(item: ConversationItem): SubagentState {
        val base = subagentStateOf(item)
        if (base != SubagentState.COMPLETED) return base
        val cached = subagentChildId(item)?.let { subagentDetailStates[it] } ?: return base
        return if (subagentTranscriptError(cached) != null) SubagentState.FAILED else base
    }

    /** Status line consistent with [subagentDisplayState]: the transcript error
     *  text when it overrides a completed card. */
    fun subagentDisplayStatusLine(item: ConversationItem): String {
        if (subagentStateOf(item) != SubagentState.COMPLETED) return subagentStatusLine(item)
        val cached = subagentChildId(item)?.let { subagentDetailStates[it] } ?: return subagentStatusLine(item)
        return subagentTranscriptError(cached) ?: subagentStatusLine(item)
    }

    private fun restoreReplayedMessageTimes() {
        // Fetch server messages off-EDT to avoid blocking the UI thread.
        val serverMessages = runCatching { service.sessionMessages(sessionId) }.getOrElse { emptyList() }
        // Cache for the replay safety net to restore error info (errorText / interrupted)
        // that ACP replay doesn't carry but the backend persists in info.error.
        serverMessageCache = serverMessages
        // Reused by the post-replay "load" snapshot reconciliation (same epoch only),
        // so opening a session costs one full message request instead of two.
        replaySnapshotFetch = timelineEpoch.get() to serverMessages
        enqueueSessionUiUpdate replayTimes@{
            if (serverMessages.isEmpty()) {
                for (i in messages.indices) {
                    val agent = messages[i] as? ConversationItem.Assistant.Text
                    if (agent != null && !agent.isComplete) {
                        agent.setState(org.deveco.code.session.model.conversation.AssistantContentState.Completed)
                        agent.updateCompletedAt(System.currentTimeMillis())
                    }
                }
                return@replayTimes
            }
            val subtaskUserIds = serverMessages
                .asSequence()
                .filter { it.role == "user" && it.hasSubtaskPart }
                .map { it.id }
                .toSet()
            if (subtaskUserIds.isNotEmpty()) {
                val parentByLocalItemId = buildMap {
                    serverMessages.forEach { message ->
                        put(message.id, message.parentID)
                        put("thought-${message.id}", message.parentID)
                        message.partIds.forEach { partId -> put(partId, message.parentID) }
                    }
                }
                val withBoundaries = insertSubtaskTurnBoundaries(messages, parentByLocalItemId, subtaskUserIds)
                replaceAllMessages(withBoundaries)
            }
            val byId = serverMessages.associateBy { it.id }
            // Subtask commands persist a user message containing only a subtask part.
            // ACP replay intentionally omits it from the visible USER sequence.
            // /compact persists the same shape (compaction part only), so it is
            // excluded here too — otherwise every USER ordinal after a compact
            // turn shifts by one against the replayed bubbles. /debug status|clear
            // persist a marker-only user message replay skips as well.
            val userTimes = serverMessages.filter {
                it.role == "user" &&
                    !it.replayInvisibleUser() &&
                    it.hasVisibleUserParts()
            }
            val localUserCount = messages.count { it is ConversationItem.User && !it.internalOnly }
            if (localUserCount != userTimes.size) {
                log.warn("restoreReplayedMessageTimes: local USER count ($localUserCount) != server USER count (${userTimes.size}) for session $sessionId; timestamps may be misaligned")
            }
            var userMatchIdx = 0
            for (i in messages.indices) {
                val msg = messages[i]
                when (msg) {
                    is ConversationItem.Assistant.Text -> {
                        val server = byId[msg.id]
                        if (server != null) {
                            msg.updateCreatedAt(server.createdAt)
                            if (msg.state == AssistantContentState.Streaming) {
                                msg.setState(
                                    org.deveco.code.session.model.conversation.AssistantContentState.Completed,
                                )
                            }
                            msg.updateCompletedAt(server.completedAt ?: 0L)
                        } else {
                            // Fallback: server message not found (e.g., interrupted message not stored
                            // by backend, ID mismatch, or persistence delay). Still mark as complete
                            // since replay finished.
                            log.warn("restoreReplayedMessageTimes: AGENT message ${msg.id} not found in server messages, marking as complete")
                            if (msg.state == AssistantContentState.Streaming) {
                                msg.setState(
                                    org.deveco.code.session.model.conversation.AssistantContentState.Completed,
                                )
                            }
                        }
                    }
                    is ConversationItem.User -> {
                        if (!msg.internalOnly && userMatchIdx < userTimes.size) {
                            replaceMessage(msg.withCreatedAt(userTimes[userMatchIdx].createdAt))
                            userMatchIdx++
                        }
                    }
                    else -> {}
                }
            }
            val withDividers = withCompactionDividers(messages.toList(), serverMessages)
            if (withDividers.size != messages.size) {
                replaceAllMessages(withDividers)
            }
        }
    }

    // Replay emits no chunk for the compaction-part-only user message, so rebuild
    // the divider the live turn showed. Anchor it before the summary assistant
    // message (the compaction user message's child): an AGENT row when the summary
    // carried text, a THOUGHT row when it carried only reasoning. When the summary
    // produced no row at all (failed compaction), close the preceding turn instead:
    // the next user bubble, or the transcript end — anchoring on the next AGENT row
    // would drop the divider INSIDE the following turn.
    private fun withCompactionDividers(
        rows: List<ConversationItem>,
        serverMessages: List<DevEcoHttpApi.SessionMessageTime>,
    ): List<ConversationItem> {
        val compactionUsers = serverMessages.filter { it.role == "user" && it.hasCompactionPart }
        if (compactionUsers.isEmpty()) return rows
        val summaryIdByParentID = serverMessages
            .filter { it.role == "assistant" && it.parentID != null }
            .associate { it.parentID!! to it.id }
        val inserts = compactionUsers.map { user ->
            val summaryId = summaryIdByParentID[user.id]
            val summaryAnchors = listOfNotNull(
                summaryId?.let { id -> rows.indexOfFirst { row -> row.id == id }.takeIf { it >= 0 } },
                summaryId?.let { id -> rows.indexOfFirst { row -> row.id == "thought-$id" }.takeIf { it >= 0 } },
            )
            val anchor = summaryAnchors.minOrNull()
                ?: rows.indexOfFirst { row ->
                    row is ConversationItem.User && row.createdAt > user.createdAt
                }
                    .takeIf { it >= 0 }
                ?: rows.size
            anchor to ConversationItem.system(
                id = "TURN-${user.id}",
                title = "",
                text = "",
                turnBoundary = true,
                compactionDivider = true,
                createdAt = user.createdAt,
            )
        }
        val result = rows.toMutableList()
        // Ascending with a running offset: compactions whose summary never landed
        // can share the tail anchor, and descending tail-inserts would reverse
        // their chronological order.
        var offset = 0
        inserts.sortedBy { it.first }.forEach { (index, divider) ->
            result.add(index + offset, divider)
            offset++
        }
        return result
    }

    private fun markLastAgentInterrupted(notBeforeMs: Long = 0) {
        if (terminalErrorHandled) return
        val idx = messages.indexOfLast {
            it is ConversationItem.Assistant.Text && !it.isComplete &&
                (notBeforeMs <= 0 || it.createdAt >= notBeforeMs)
        }
        if (idx >= 0) {
            (messages[idx] as? ConversationItem.Assistant.Text)?.apply {
                setState(org.deveco.code.session.model.conversation.AssistantContentState.Interrupted())
                updateCompletedAt(System.currentTimeMillis())
            }
        } else if (notBeforeMs <= 0 || messages.none {
                // A projected shell that the backend stamped complete already carries
                // this turn's marker; a second placeholder would stack two footers.
                it is ConversationItem.Assistant.Text && it.interrupted && it.createdAt >= notBeforeMs
            }) {
            val placeholder = ConversationItem.agent(
                id = "AGENT-${System.nanoTime()}",
                text = "",
                state = org.deveco.code.session.model.conversation.AssistantContentState.Interrupted(),
            )
            // A bounded call inserts the marker inside its own turn (right after that
            // turn's prompt) instead of at the list end, so a later prompt's rows keep
            // their own turn grouping and footer anchor.
            val anchor = if (notBeforeMs > 0) {
                messages.indexOfLast {
                    it is ConversationItem.User && it.createdAt >= notBeforeMs
                } + 1
            } else {
                messages.size
            }
            val at = if (anchor in 1..messages.size) anchor else messages.size
            insertMessage(at, placeholder)
        }
        // 持久化中断标志：记录本轮 USER 消息在回放顺序中的索引；subtask 回合没有
        // 该索引（-1），不能借用上一条消息的索引，否则重开后会误标为中断。
        // 以便 replay 时恢复 "Generation cancelled" 标志
        val interruptedIdx = activeUserMsgIndex
        if (interruptedIdx >= 0) {
            val existing = SessionStorage.loadInterruptedIndices(project, sessionId)
            if (interruptedIdx !in existing) {
                SessionStorage.saveInterruptedIndices(project, sessionId, existing + interruptedIdx)
            }
        }
    }

    private fun markLastAgentWithError(errorText: String) {
        terminalErrorHandled = true
        val idx = messages.indexOfLast {
            it is ConversationItem.Assistant.Text && !it.isComplete
        }
        if (idx >= 0) {
            val updated = messages[idx] as? ConversationItem.Assistant.Text
            updated?.apply {
                setState(
                    if (interrupted) {
                        org.deveco.code.session.model.conversation.AssistantContentState.Interrupted(errorText)
                    } else {
                        org.deveco.code.session.model.conversation.AssistantContentState.Failed(errorText)
                    },
                )
                updateCompletedAt(System.currentTimeMillis())
            }
            updated?.let { conversationThread.moveMessageToEnd(it.id) }
        } else {
            appendMessage(
                ConversationItem.agent(
                    id = "AGENT-${System.nanoTime()}",
                    text = "",
                    state = org.deveco.code.session.model.conversation.AssistantContentState.Failed(errorText),
                ),
            )
        }
    }

    // A replayed failure is keyed by its server message id: stamp the error on
    // that message's own item (partial output that failed mid-stream) or create
    // the error item at the current position — during replay the arrival order
    // IS the chronological order, so unlike markLastAgentWithError nothing is
    // ever moved. The server id also lets restoreReplayedMessageTimes match
    // timestamps instead of warning about a synthetic placeholder id.
    private fun markAgentError(id: String, errorText: String) {
        terminalErrorHandled = true
        val idx = messages.indexOfFirst { it.id == id && it is ConversationItem.Assistant.Text }
        if (idx >= 0) {
            (messages[idx] as? ConversationItem.Assistant.Text)?.apply {
                setState(
                    if (interrupted) {
                        org.deveco.code.session.model.conversation.AssistantContentState.Interrupted(errorText)
                    } else {
                        org.deveco.code.session.model.conversation.AssistantContentState.Failed(errorText)
                    },
                )
                updateCompletedAt(System.currentTimeMillis())
            }
            return
        }
        appendMessage(
            ConversationItem.agent(
                id = id,
                text = "",
                state = org.deveco.code.session.model.conversation.AssistantContentState.Failed(errorText),
            ),
        )
    }

    // Section 7: the model may finish normally to ask a question or summarize
    // while IN_PROGRESS todos remain — its own message is then the
    // explanation, and no interruption card should fire.
    private fun lastAgentHasVisibleText(): Boolean {
        val last = messages.lastOrNull { it is ConversationItem.Assistant.Text } ?: return false
        return last.text.isNotBlank()
    }

    private fun turnFailureMessage(failure: TurnDiagnostics.StreamFailure?): String {
        if (failure == null) return MyMessageBundle.message("session.error.turnEndedIncomplete")
        return when (failure.category) {
            TurnDiagnostics.Category.TIMEOUT -> MyMessageBundle.message("session.error.turnTimeout", failure.detail)
            TurnDiagnostics.Category.NETWORK -> MyMessageBundle.message("session.error.turnNetwork", failure.detail)
            TurnDiagnostics.Category.AUTH -> MyMessageBundle.message("session.error.turnAuth", failure.detail)
            TurnDiagnostics.Category.SERVER -> MyMessageBundle.message("session.error.turnServer", failure.detail)
            TurnDiagnostics.Category.UNKNOWN -> MyMessageBundle.message("session.error.turnEndedIncomplete")
        }
    }

    private fun updateUi(action: () -> Unit) = ApplicationManager.getApplication().invokeLater {
        if (disposed) {
            log.warn("updateUi skipped: SessionController disposed, sessionId=$sessionId")
        } else {
            action()
        }
    }

    private fun error(key: String, e: Exception) =
        MyMessageBundle.message(key, errorMessage(e))

    private fun cancelledPermission() =
        RequestPermissionResponse(RequestPermissionOutcome.Cancelled)

    private suspend fun onElicitationRequest(request: ElicitationRequest): ElicitationResponse? {
        if (request.sessionId != sessionId || disposed) return null
        // Headless is fine: the card is state-driven and renders when an editor
        // re-attaches, and awaiting below suspends instead of parking a thread.
        log.info(
            "Elicitation accepted: sessionId=$sessionId, project=${project.name}, " +
                "detached=$detached, title=${request.title}, fields=${request.fields.size}",
        )
        val result = CompletableFuture<ElicitationResponse>()
        pendingElicitationResult = result
        val unregister = service.registerQuestionCompleter(sessionId) { answers ->
            result.complete(
                if (answers == null) {
                    ElicitationResponse(answers = emptyMap(), accepted = false)
                } else {
                    ElicitationResponse(
                        answers = request.fields.mapIndexed { index, field ->
                            field.key to answers.getOrNull(index).orEmpty()
                        }.toMap(),
                        accepted = true,
                    )
                },
            )
        }
        updateUi {
            if (result.isDone) return@updateUi
            pendingElicitation.value = ElicitationItem(
                title = request.title,
                fields = request.fields.map { field ->
                    ElicitationFieldItem(
                        key = field.key,
                        title = field.title,
                        question = field.question,
                        options = field.options.map { option ->
                            ElicitationOptionItem(option.value, option.label, option.description)
                        },
                        multiple = field.multiple,
                        required = field.required,
                        allowCustom = field.allowCustom,
                    )
                },
                onSubmit = { answers ->
                    pendingElicitation.value = null
                    result.complete(
                        ElicitationResponse(
                            answers = answers.orEmpty(),
                            accepted = answers != null,
                        ),
                    )
                },
            )
        }
        return try {
            result.awaitCancellable()
        } catch (cancelled: CancellationException) {
            cancelPendingElicitation()
            throw cancelled
        } finally {
            unregister()
            if (pendingElicitationResult === result) pendingElicitationResult = null
        }
    }
    fun dismissElicitation() {
        pendingElicitation.value?.onSubmit?.invoke(null)
    }

    // ── Subagent tabs & details ────────────────────────────────────────────

    // In-panel tab strip: each tab is either the session's subagent list or
    // one child's transcript. Controller-owned so tabs survive recomposition;
    // several DETAIL tabs may coexist and titles may duplicate.
    val subagentTabs = mutableStateListOf<SubagentTab>()
    var activeSubagentTabId by mutableStateOf<String?>(null)
    val subagentDetailStates = mutableStateMapOf<String, SubagentDetailsState>()
    private var subagentTabSeq = 0

    val activeSubagentTab: SubagentTab?
        get() = subagentTabs.firstOrNull { it.id == activeSubagentTabId }

    /** Chat row click: focus the child's own tab, or take back a backed-out one. */
    fun openSubagentDetails(item: ConversationItem) {
        val child = subagentChildId(item) ?: return
        val title = subagentCardTitle(item)
        val existing = subagentTabs.firstOrNull {
            it.view == SubagentDetailsView.DETAIL && it.childSessionId == child
        }
        if (existing != null) {
            selectSubagentTab(existing.id)
            return
        }
        // A tab that was backed out to the list still belongs to this child
        // (its origin survives the flip): reuse it instead of accumulating a
        // new tab for the same subagent.
        val backedOut = subagentTabs.firstOrNull {
            it.view == SubagentDetailsView.LIST && it.childSessionId == child
        }
        if (backedOut != null) {
            selectSubagentTab(backedOut.id)
            flipActiveTab(SubagentDetailsView.DETAIL, child, title)
            loadSubagentTranscript(child, title, silent = subagentDetailStates.containsKey(child))
            return
        }
        addSubagentTab(SubagentDetailsView.DETAIL, child, title)
        loadSubagentTranscript(child, title)
    }

    /** A list card click: flip this tab in place to that child's transcript. */
    fun openSubagentDetailsFromList(item: ConversationItem) {
        val child = subagentChildId(item) ?: return
        val title = subagentCardTitle(item)
        flipActiveTab(SubagentDetailsView.DETAIL, child, title)
        loadSubagentTranscript(child, title, silent = subagentDetailStates.containsKey(child))
    }

    /** Tab/card title for a THINK card: the task description, else its text. */
    internal fun subagentCardTitle(item: ConversationItem): String =
        (item as? ToolItem)?.displayTitle()?.takeIf { it.isNotBlank() }
            ?: item.text.takeIf { it.isNotBlank() }
            ?: MyMessageBundle.message("session.tool.call")

    /** Back chevron: flip this tab in place to the list, renamed "Subagent". */
    fun showSubagentDetailsList() {
        val tab = activeSubagentTab ?: return
        // The child origin survives the flip so a later chat-row click on the
        // same subagent can take this tab back instead of opening a new one.
        flipActiveTab(SubagentDetailsView.LIST, tab.childSessionId, MyMessageBundle.message("subagents.title"))
        scheduleSubagentDetailsPolling()
    }

    /** Running-banner click: focus an existing LIST tab, else create one. */
    fun openSubagentList() {
        val existing = subagentTabs.firstOrNull { it.view == SubagentDetailsView.LIST }
        if (existing != null) selectSubagentTab(existing.id)
        else addSubagentTab(SubagentDetailsView.LIST, "", MyMessageBundle.message("subagents.title"))
    }

    fun selectSubagentTab(tabId: String) {
        if (activeSubagentTabId == tabId) return
        activeSubagentTabId = tabId
        refreshActiveTabTranscript()
    }

    fun closeSubagentTab(tabId: String) {
        val index = subagentTabs.indexOfFirst { it.id == tabId }
        if (index < 0) return
        subagentTabs.removeAt(index)
        if (activeSubagentTabId == tabId) activeSubagentTabId = subagentTabs.lastOrNull()?.id
        refreshActiveTabTranscript()
    }

    private fun addSubagentTab(view: SubagentDetailsView, child: String, title: String) {
        subagentTabSeq++
        val tab = SubagentTab("stab-$subagentTabSeq", view, child, title)
        subagentTabs += tab
        activeSubagentTabId = tab.id
    }

    private fun flipActiveTab(view: SubagentDetailsView, child: String, title: String) {
        val id = activeSubagentTabId ?: return
        val index = subagentTabs.indexOfFirst { it.id == id }
        if (index < 0) return
        subagentTabs[index] = subagentTabs[index].copy(view = view, childSessionId = child, title = title)
    }

    /** Keeps a switched-to DETAIL tab fresh: load, silent-refresh, or stop polling. */
    private fun refreshActiveTabTranscript() {
        val tab = activeSubagentTab
        if (tab == null || tab.view != SubagentDetailsView.DETAIL) {
            scheduleSubagentDetailsPolling()
            return
        }
        when {
            // First open loads fresh; a revisit always reloads (silently) so a
            // child that finished while the user was on another tab does not
            // leave a stale transcript on screen.
            !subagentDetailStates.containsKey(tab.childSessionId) ->
                loadSubagentTranscript(tab.childSessionId, tab.title)
            else -> loadSubagentTranscript(tab.childSessionId, tab.title, silent = true)
        }
    }

    fun isSubagentRunning(childSessionId: String): Boolean =
        subagentListItems().any {
            subagentChildId(it) == childSessionId && subagentStateOf(it) == SubagentState.RUNNING
        }

    /** Stops every running subagent of this session (the list's 全部停止 action). */
    fun stopAllSubagents() {
        subagentListItems()
            .filter { subagentStateOf(it) == SubagentState.RUNNING }
            .forEach { subagentChildId(it)?.let(::stopSubagent) }
    }

    private val missingSubagentModelLogged = mutableSetOf<String>()

    /** Child-session model (provider, model) recovered by [reconcileMissingChildSessions]. */
    private val childModelByItemId = mutableStateMapOf<String, Pair<String, String>>()

    /**
     * Display string for a card's model row, e.g. "DevEco Code/GLM-5.3": the
     * child's own task metadata first (always a concrete model, never the
     * selector's Auto), then the reconciled child row, then the session's
     * concrete selection. Provider ids resolve through the model catalog so
     * the wording matches the composer's option list.
     */
    fun subagentModelDisplay(item: ConversationItem): String? {
        val pair = subagentModelMetaOf(item.toolCall()?.rawOutput())
            ?: childModelByItemId[item.id]
            ?: selectedModel
                ?.takeIf { it.providerId.isNotBlank() && it.modelId.isNotBlank() }
                ?.let { it.providerId to it.modelId }
            ?: return null
        return catalogModelName(pair.first, pair.second) ?: "${pair.first}/${pair.second}"
    }

    private fun catalogModelName(providerId: String, modelId: String): String? =
        models.firstOrNull { it.providerId == providerId && it.modelId == modelId }?.name

    /** Once-per-card debug hint when task metadata carries no model for the row. */
    fun noteMissingSubagentModel(itemId: String) {
        if (missingSubagentModelLogged.add(itemId)) {
            log.debug("subagent card $itemId: no model in task metadata; model row hidden")
        }
    }

    /** Stops a running subagent; the HTTP abort reaches child sessions, ACP cancel does not. */
    fun stopSubagent(childSessionId: String) {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || detached || project.isDisposed) return@executeOnPooledThread
            runCatching { service.abortSession(childSessionId) }
                .onFailure { log.debug("Failed to abort subagent $childSessionId", it) }
        }
    }

    /** All THINK cards of this session, stream order: the panel's list state. */
    fun subagentListItems(): List<ConversationItem> =
        messages.filter { it.toolCall()?.kind() == ToolKind.THINK }

    private fun loadSubagentTranscript(childSessionId: String, title: String, silent: Boolean = false) {
        // A silent refresh (poll tick or tab switch) keeps the current rows on
        // screen instead of flashing a loading state.
        val carried = subagentDetailStates[childSessionId]?.takeIf { silent }
        subagentDetailStates[childSessionId] = SubagentDetailsState(
            childSessionId = childSessionId,
            title = title,
            loading = carried == null,
            entries = carried?.entries.orEmpty(),
            messageCount = carried?.messageCount ?: 0,
            truncated = carried?.truncated ?: false,
            error = carried?.error,
        )
        // The transcript read is blocking HTTP: keep it off the EDT and hand
        // only the parsed entries back to the UI thread.
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || project.isDisposed) return@executeOnPooledThread
            // Detached mid-load: never leave the pane stuck on loading; a later
            // tab revisit (refreshActiveTabTranscript) repopulates it.
            if (detached) {
                updateUi {
                    subagentDetailStates[childSessionId]?.let { s ->
                        subagentDetailStates[childSessionId] = s.copy(loading = false)
                    }
                }
                return@executeOnPooledThread
            }
            val result = runCatching { service.sessionTranscript(childSessionId) }
                .onFailure { log.debug("Failed to load subagent transcript for $childSessionId", it) }
            updateUi {
                val current = subagentDetailStates[childSessionId] ?: return@updateUi
                subagentDetailStates[childSessionId] = result.fold(
                    onSuccess = {
                        current.copy(
                            loading = false,
                            entries = it.entries,
                            messageCount = it.messageCount,
                            truncated = it.truncated,
                            error = null,
                        )
                    },
                    onFailure = {
                        // A failed poll tick must not wipe rows or raise an error banner.
                        if (silent) current.copy(loading = false)
                        else current.copy(loading = false, error = it.message ?: it.javaClass.simpleName)
                    },
                )
                scheduleSubagentDetailsPolling()
            }
        }
    }

    private var subagentDetailsPoller: Timer? = null

    /**
     * Keeps the visible running subagent transcript fresh: a 3s tick re-reads
     * the active DETAIL tab while its child runs, takes one final full read
     * when it settles, and stops otherwise. Re-armed after every load.
     */
    private fun scheduleSubagentDetailsPolling() {
        val tab = activeSubagentTab
        val running = tab != null &&
            tab.view == SubagentDetailsView.DETAIL &&
            isSubagentRunning(tab.childSessionId)
        if (!running) {
            stopSubagentDetailsPolling()
            return
        }
        if (subagentDetailsPoller?.isRunning == true) return
        subagentDetailsPoller = Timer(SUBAGENT_DETAILS_POLL_MS) {
            val current = activeSubagentTab
            if (current == null || current.view != SubagentDetailsView.DETAIL) return@Timer
            val state = subagentDetailStates[current.childSessionId] ?: return@Timer
            if (state.loading) return@Timer
            val stillRunning = isSubagentRunning(current.childSessionId)
            loadSubagentTranscript(current.childSessionId, current.title, silent = true)
            if (!stillRunning) stopSubagentDetailsPolling()
        }.apply {
            isRepeats = true
            start()
        }
    }

    private fun stopSubagentDetailsPolling() {
        subagentDetailsPoller?.stop()
        subagentDetailsPoller = null
    }

    private fun cancelPendingElicitation() {
        pendingElicitation.value = null
        pendingElicitationResult?.complete(ElicitationResponse(answers = emptyMap(), accepted = false))
        pendingElicitationResult = null
    }

    // Suspends the ACP request coroutine instead of parking its thread: a pending
    // card costs a suspended continuation, so waiting for the user is free and
    // hundreds of concurrent sessions with open questions pin no threads.
    private suspend fun <T> CompletableFuture<T>.awaitCancellable(): T = suspendCancellableCoroutine { cont ->
        whenComplete { value, error ->
            if (error == null) cont.resume(value) else cont.resumeWithException(error)
        }
    }

    // A question asked while this controller was not the routed/visible one never reaches
    // onElicitationRequest; re-render it from the backend's pending list so (re)opening the
    // tab always surfaces an answerable card instead of an unexplained spinning turn.
    private fun recoverPendingElicitation() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val pending = service.pendingQuestions().firstOrNull { it.sessionId == sessionId } ?: return@executeOnPooledThread
            updateUi {
                if (disposed || detached || pendingElicitation.value != null) return@updateUi
                pendingElicitation.value = ElicitationItem(
                    title = pending.fields.firstOrNull()?.header?.takeIf { it.isNotBlank() } ?: "Question",
                    fields = pending.fields.mapIndexed { index, field ->
                        ElicitationFieldItem(
                            key = "question_$index",
                            title = field.header,
                            question = field.question,
                            options = field.options.map { ElicitationOptionItem(it.label, it.label, it.description) },
                            multiple = field.multiple,
                            required = true,
                            allowCustom = field.custom,
                        )
                    },
                    onSubmit = { answers ->
                        pendingElicitation.value = null
                        val ordered = answers?.let { selected ->
                            pending.fields.indices.map { index -> selected["question_$index"].orEmpty() }
                        }
                        // Answer through the owner's suspended RPC when it still exists;
                        // HTTP only when no controller owns the request anymore.
                        if (!service.completeQuestion(sessionId, ordered)) {
                            ApplicationManager.getApplication().executeOnPooledThread {
                                if (ordered == null) service.rejectQuestion(pending.id)
                                else service.replyQuestion(pending.id, ordered)
                            }
                        }
                    },
                )
                log.info("Recovered pending question into UI: sessionId=$sessionId, requestID=${pending.id}")
            }
        }
    }

    // Append a SYSTEM/error message DIRECTLY to the in-memory message list (synchronous, any
    // thread safe because `messages` is a SnapshotStateList). We deliberately avoid addMessage()
    // here because that function dispatches via updateUi -> invokeLater, which may be dropped when
    // invokeLater coalescing kicks in during heavy EDT activity —leaving the user with exactly
    // zero visible UI feedback for their failed request, which is the bug reported in this session.
    // Persistent storage is best-effort via updateUi; the user seeing the error is more important.
    private fun appendErrorMessageNow(text: String, idPrefix: String? = null): ConversationItem {
        // SYSTEM cards always represent a user-visible failure (unsupported attachment, 0-token
        // agent reply, send exception, —. Log at WARN so the severity is obvious in traces.
        log.debug("Showing SYSTEM error card: ${text.take(200)}")
        return appendSystemMessageNow(
            MyMessageBundle.message("session.message.system"),
            text,
            idPrefix = idPrefix,
        )
    }

    // Same thread-safety reasoning as appendErrorMessageNow: for USER (and any other role) that
    // must render reliably (e.g. because the user typed nothing and we need to show what
    // attachments they sent), write straight to the snapshot list + best-effort persist.
    // If `text` is blank we fall back to rendering the attachment names so the card is never 0px.
    private fun appendUserMessageNow(
        text: String,
        attachmentsForDisplay: List<AttachmentItem>,
        fileRefs: List<FileReference> = emptyList(),
        internalOnly: Boolean = false,
        idPrefix: String? = null,
        sourceMessageId: String? = null,
    ): ConversationItem.User {
        val displayText = text.ifBlank { "" }
        val id = "${idPrefix ?: "USER-"}${System.nanoTime()}"
        val item = conversationThread.upsertUser(
            input = conversationInput(id, displayText, fileRefs),
            internalOnly = internalOnly,
            attachments = attachmentsForDisplay,
            fileReferences = fileRefs,
            sourceMessageId = sourceMessageId,
        )
        log.info(
            "appendUserMessageNow id=${item.id} textLen=${displayText.length} " +
                "attachments=${attachmentsForDisplay.size} fileRefs=${fileRefs.size}",
        )
        return item
    }

    private fun appendSystemMessageNow(
        title: String,
        text: String,
        internalOnly: Boolean = false,
        idPrefix: String? = null,
        sourceMessageId: String? = null,
    ): ConversationItem.System {
        val id = "${idPrefix ?: "SYSTEM-"}${System.nanoTime()}"
        val item = ConversationItem.system(
            id = id,
            title = title,
            text = text,
            internalOnly = internalOnly,
            sourceMessageId = sourceMessageId,
        )
        appendMessage(item)
        log.info("appendSystemMessageNow id=$id textLen=${text.length}")
        return item
    }

    // Returns a list of attachment names + MIME types that the plugin KNOWS will produce a
    // zero-token response from ACP. For these we short-circuit the request entirely and show a
    // user-visible error instead of spending time on a round-trip we know will fail. See
    // debug-attachment-no-response.md for the underlying evidence (ACP stopReason=END_TURN,
    // inputTokens=0, outputTokens=0).
    private fun collectUnsupportedAttachmentNames(attachments: List<AttachmentItem>): List<String> {
        return attachments.mapNotNull { att ->
            if (att.isImage) return@mapNotNull null
            if (isTextLikeMimeType(att.mimeType)) return@mapNotNull null
            val mime = att.mimeType.ifBlank { "application/octet-stream" }
            // Images and text/plain/code are the only two categories ACP actually processes
            // without returning 0 tokens. Everything else (docx, xlsx, pptx, pdf, zip, arbitrary
            // binary, mime types we don't recognise) is unsupported for now.
            "${att.name} ($mime)"
        }
    }


    fun submitFeedback(messageId: String, type: String?) {
        val event = when (type) {
            "like" -> "feedback_like"
            "dislike" -> "feedback_dislike"
            else -> return
        }
        log.info("Feedback submitted: $event for message $messageId")
    }

    fun reportMessage(messageId: String, reason: String) {
        log.debug("Message reported: $messageId, reason: $reason")
    }
}
