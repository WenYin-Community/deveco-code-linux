package org.deveco.code.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.agentclientprotocol.model.*
import com.intellij.ide.SaveAndSyncHandler
import com.intellij.ide.BrowserUtil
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
import org.deveco.code.acp.DevEcoHttpApi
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
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.command.SkillExpansionIndex
import org.deveco.code.session.model.SubagentDetailsState
import org.deveco.code.session.model.SubagentDetailsView
import org.deveco.code.session.model.SubagentTab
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
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Timer

private const val SUBAGENT_DETAILS_POLL_MS = 3000

// AI benefits page opened from the credit-exhausted card. The system property
// still overrides it so an intranet test environment can point elsewhere.
private const val DEFAULT_AI_BENEFITS_URL =
    "https://developer.huawei.com/consumer/cn/personalcenter/myAiBenefits/overview"

/**
 * URL the credit-exhausted card opens. A configured system property wins so an
 * intranet test environment can redirect it; an invalid scheme falls back to the
 * official page so the card never silently stops navigating.
 */
internal fun resolveAiBenefitsUrl(configured: String?): String {
    val override = configured?.trim().orEmpty()
    if (override.startsWith("https://") || override.startsWith("http://")) return override
    return DEFAULT_AI_BENEFITS_URL
}

internal fun normalizeChildTitle(title: String): String = title.substringBefore(" (@").trim()

/**
 * Children available for relinking, keyed by normalized title, excluding ids
 * already claimed by cards whose metadata survived. Same-named parallel
 * subagents must never share a child.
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

    /**
     * Answers a permission prompt from a desktop toast. Returns false when the
     * request is gone or the option is not one of its choices, so the caller can
     * fall back to opening the session instead of cancelling the request.
     */
    fun answerPermission(messageId: String, optionId: String): Boolean {
        if (!permissionRequests.hasPendingOption(messageId, optionId)) return false
        selectPermissionOption(messageId, optionId)
        return true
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
            chatSession.draft.text = it.draft
            it.promptParts.forEach(chatSession.draft::addContextPart)
            chatSession.draft.restoreTextOrder(it.textFollowsContext)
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
    private val sessionContext: SessionContext by lazy {
        SessionContext(
            chatSession = chatSession,
            project = project,
            acp = service,
            sessionOptions = sessionOptions,
            sessionCommands = sessionCommands,
            sessionUpdateQueue = sessionUpdateQueue,
            runOnUi = ::enqueueSessionUiUpdate,
            onPermissionToolCall = ::capturePermissionToolCall,
            // Resolved lazily: the loader is created after this context.
            onPromptSubmitting = { conversationLoader.advanceSnapshotEpoch() },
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
     * Cleared on idle transitions, prompt start/end, and the first live update
     * after the backend's scheduled retry attempt.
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
        completionNotifier?.clear(sessionId)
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
    private val completionNotifier: SessionCompletionNotifier? by lazy {
        project.getService(SessionCompletionNotifier::class.java)
    }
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
                        if (chatSession.lifecycle.isHeadless) {
                            completionNotifier?.notifyCompleted(sessionId, event.activityId)
                        }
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
    private val turnWatchdog = TurnWatchdog(
        context = sessionContext,
        connection = turnEventConnection,
        onTimeout = promptTurn::timeout,
        log = log,
    )
    private val turnNoResponseListener = TurnNoResponseListener(
        context = sessionContext,
        connection = turnEventConnection,
        selectedModelId = { selectedModel?.id },
        selectedProviderId = { selectedModel?.providerId },
        appendError = { message ->
            conversationThread.appendSystemMessage(
                MyMessageBundle.message("session.message.system"),
                message,
                idPrefix = PROVISIONAL_ERROR_ID_PREFIX,
            )
        },
    )
    private val canonicalResultHandler = CanonicalResultHandler(
        context = sessionContext,
        connection = turnEventConnection,
        log = log,
    )
    private val sessionUpdateRouter = SessionUpdateRouter(
        sessionId = { sessionId },
        queue = sessionUpdateQueue,
        onLiveTurnEvent = ::handleLiveTurnEvent,
        isSessionLoading = { sessionLoading },
        isPrompting = { prompting },
        isServerTurn = { serverTurn },
        isStopped = { stopped },
        finishThought = conversationStream::finishThought,
        resetAnonymousUserReplay = conversationLoader::resetAnonymousUserReplay,
        onAgentMessage = conversationStream::onAgentMessage,
        onTerminalTurnError = promptTurn::failActiveTurn,
        onUserMessage = conversationLoader::handleUserMessage,
        onThought = conversationStream::onThought,
        onToolCall = toolCallProjection::apply,
        applyCurrentMode = sessionOptions::applyCurrentMode,
        updateConfigOptions = { options -> sessionOptions.updateConfigOptions(options) },
        acceptAvailableCommands = sessionCommands::acceptAvailableCommands,
        handleUsageUpdate = ::handleUsageUpdate,
        reportOrderingWarning = { message -> log.warn(message) },
        onOutOfWindowMessage = { conversationLoader.refreshSnapshot("out-of-window-message") },
        log = log,
    )

    private fun enqueueSessionUiUpdate(action: () -> Unit) {
        sessionUpdateQueue.enqueue(action)
    }

    private fun handleUsageUpdate(used: Long, size: Long) {
        val memoryLimitWasReached = conversationThread.tokenUsage.memoryLimitReached
        if (!conversationThread.tokenUsage.accept(used, size)) {
            log.warn(
                "handleUsageUpdate: rejecting used=0 overwrite, prior usedTokens=" +
                    "${conversationThread.tokenUsage.usedTokens} " +
                    "preserved, size=$size, sessionId=$sessionId",
            )
            return
        }
        log.info(
            "UsageUpdate received: used=$used, size=$size, " +
                "customLimit=${conversationThread.tokenUsage.customTokenLimit}, " +
                "effectiveTotal=${conversationThread.tokenUsage.effectiveTotalTokens}",
        )
        if (!memoryLimitWasReached && conversationThread.tokenUsage.memoryLimitReached) {
            log.info(
                "Memory limit reached: used=$used, " +
                    "effectiveTotal=${conversationThread.tokenUsage.effectiveTotalTokens}",
            )
        } else if (memoryLimitWasReached && !conversationThread.tokenUsage.memoryLimitReached) {
            log.info(
                "Memory limit cleared: used=$used, " +
                    "effectiveTotal=${conversationThread.tokenUsage.effectiveTotalTokens}",
            )
        }
    }

    // Turn events flowing while a stop is pending prove the cancel lost the
    // pipe-order race: the prompt is now admitted, so re-send the cancel behind
    // it and release the stop feedback.
    private fun handleLiveTurnEvent() {
        conversationThread.activeActivityId
            ?.let(conversationThread::activity)
            ?.markActivity(System.currentTimeMillis())
        promptTurn.onLiveTurnEvent(isResponding = { responding })
        // Updates from the failed attempt can arrive after the retry status on
        // the independent ACP stream. Keep the notice until the backend's
        // advertised retry time; the first update after that is live output.
        val next = chatSession.status.retryNextAt
        if (retryNotice != null && next != null && System.currentTimeMillis() >= next) {
            retryNotice = null
        }
    }

    private fun onToolApplied(change: ToolChange) {
        val item = change.current
        val previous = change.previous
        val tool = item.toolCall()
        val previousTool = previous
        val childSessionId = if ((tool?.kind() ?: previousTool?.kind()) == ToolKind.THINK) {
            AcpToolInputParser.childSessionId(tool?.rawOutput())
                ?: AcpToolInputParser.parseTaskWrapper(item.text)?.id
                ?: AcpToolInputParser.childSessionId(previousTool?.rawOutput())
        } else {
            AcpToolInputParser.childSessionId(previousTool?.rawOutput())
        }
        if (conversationThread.sourceMessageId(item.id) == null) {
            conversationThread.bindSourceMessageId(item.id, conversationStream.activeAssistantMessageId)
        }
        childSessionId?.let {
            childSessionByItemId[item.id] = it
            val model = subagentModelMetaOf(tool?.rawOutput())
                ?: previousTool?.rawOutput()?.let(::subagentModelMetaOf)
            if (model != null) childModelByItemId[item.id] = model
        }
        if (previous == null) {
            expandedTools[item.id] = item.status() == ToolCallStatus.FAILED
        } else if (item.status() == ToolCallStatus.FAILED &&
            previous.status() != ToolCallStatus.FAILED
        ) {
            expandedTools[item.id] = true
        }
        if (!sessionLoading &&
            item.status() == ToolCallStatus.COMPLETED &&
            previous?.status() != ToolCallStatus.COMPLETED &&
            item.kind() == ToolKind.EXECUTE
        ) {
            SaveAndSyncHandler.getInstance().scheduleRefresh()
        }
    }

    private fun capturePermissionToolCall(request: RequestPermissionRequest) {
        (toolItemFrom(request.toolCall) as? ConversationItem.Assistant.ToolItem.FileMutation)
            ?.let(editTracker::captureFromPermission)
    }

    // One answer is split into several AGENT items whenever a tool call separates the
    // streamed text (each text block carries its own messageId). Copy needs the turn's
    // answer re-joined across those segments without crossing the next logical turn.
    fun turnAgentText(item: ConversationItem): String = collectTurnAgentText(conversationThread.items(), item)

    private fun addSystemMessage(title: String, text: String) = enqueueSessionUiUpdate {
        conversationThread.appendSystemMessage(title, text)
    }

    /** Applies the UI-derived parts of a planned snapshot; runs on the EDT. */
    private fun applySnapshotUi(plan: SnapshotPlan) {
        plan.canonical.filter {
            (it as? ToolItem)?.status() == ToolCallStatus.FAILED
        }.forEach {
            if (it.id !in expandedTools) expandedTools[it.id] = true
        }

        val todo = plan.canonical.asReversed().firstOrNull {
            isTodoTool(it) && parseTodoDockItems(it.toolCall()?.rawInput(), it.id).isNotEmpty()
        }
        if (todo != null) {
            val parsed = parseTodoDockItems(todo.toolCall()?.rawInput(), todo.id)
            todoDockHandler.restore(parsed)
        }
        reconcileMissingChildSessions()
    }

    private val childSessionByItemId = ConcurrentHashMap<String, String>()
    private val childModelByItemId = mutableStateMapOf<String, Pair<String, String>>()
    private val missingSubagentModelLogged = mutableSetOf<String>()

    /**
     * Error/abort part states drop their metadata, so replayed cancelled THINK
     * cards lose the child-session link. Match surviving child rows back by
     * title and dispatch order, and recover each child's model for the card row.
     */
    private fun reconcileMissingChildSessions() {
        val items = conversationThread.items()
        if (items.none { it.toolCall()?.kind() == ToolKind.THINK && subagentChildId(it) == null }) return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || detached || project.isDisposed) return@executeOnPooledThread
            val children = runCatching { service.sessionChildren(sessionId) }
                .onFailure { log.debug("sessionChildren failed for $sessionId", it) }
                .getOrDefault(emptyList())
            if (children.isEmpty()) return@executeOnPooledThread
            enqueueSessionUiUpdate {
                val current = conversationThread.items()
                val missing = current.filter {
                    it.toolCall()?.kind() == ToolKind.THINK && subagentChildId(it) == null
                }
                if (missing.isEmpty()) return@enqueueSessionUiUpdate
                val claimed = current.mapNotNullTo(mutableSetOf(), ::subagentChildId)
                val pools = reconcilePools(children, claimed)
                for ((title, cards) in missing.groupBy(::subagentCardTitle)) {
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

    /** Child session id from raw output, task wrapper, or the replay side table. */
    internal fun subagentChildId(item: ConversationItem): String? {
        val tool = item.toolCall() ?: return null
        return AcpToolInputParser.childSessionId(tool.rawOutput())
            ?: AcpToolInputParser.parseTaskWrapper(item.text)?.id
            ?: childSessionByItemId[item.id]
    }

    /** Terminal error of a loaded child transcript, if its final row is an error. */
    fun subagentTranscriptError(state: SubagentDetailsState): String? {
        val last = state.entries.lastOrNull() ?: return null
        return if (last.kind == DevEcoHttpApi.TranscriptKind.ERROR) last.text.takeIf { it.isNotBlank() } else null
    }

    /** End time from the transcript's last message stamp, or zero when unknown. */
    fun subagentTranscriptEndedAt(state: SubagentDetailsState): Long {
        val last = state.entries.lastOrNull() ?: return 0L
        return last.completedAt.takeIf { it > 0 } ?: last.createdAt
    }

    /** Card state, overridden by a cached transcript that ends on an error. */
    fun subagentDisplayState(item: ConversationItem): SubagentState {
        val base = subagentStateOf(item)
        if (base != SubagentState.COMPLETED) return base
        val cached = subagentChildId(item)?.let { subagentDetailStates[it] } ?: return base
        return if (subagentTranscriptError(cached) != null) SubagentState.FAILED else base
    }

    /** Status line consistent with [subagentDisplayState]. */
    fun subagentDisplayStatusLine(item: ConversationItem): String {
        if (subagentStateOf(item) != SubagentState.COMPLETED) return subagentStatusLine(item)
        val cached = subagentChildId(item)?.let { subagentDetailStates[it] } ?: return subagentStatusLine(item)
        return subagentTranscriptError(cached) ?: subagentStatusLine(item)
    }

    // ── Subagent tabs & details ────────────────────────────────────────────

    val subagentTabs = mutableStateListOf<SubagentTab>()
    var activeSubagentTabId by mutableStateOf<String?>(null)
    val subagentDetailStates = mutableStateMapOf<String, SubagentDetailsState>()
    private var subagentTabSeq = 0
    private var subagentDetailsPoller: Timer? = null

    val activeSubagentTab: SubagentTab?
        get() = subagentTabs.firstOrNull { it.id == activeSubagentTabId }

    /** Chat row click: focus the child's tab, or take back a backed-out one. */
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

    /** Back chevron: flip this tab in place to the list. */
    fun showSubagentDetailsList() {
        val tab = activeSubagentTab ?: return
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
        loadSubagentTranscript(
            tab.childSessionId,
            tab.title,
            silent = subagentDetailStates.containsKey(tab.childSessionId),
        )
    }

    fun isSubagentRunning(childSessionId: String): Boolean =
        subagentListItems().any {
            subagentChildId(it) == childSessionId && subagentStateOf(it) == SubagentState.RUNNING
        }

    /** Stops every running subagent of this session. */
    fun stopAllSubagents() {
        subagentListItems()
            .filter { subagentStateOf(it) == SubagentState.RUNNING }
            .forEach { subagentChildId(it)?.let(::stopSubagent) }
    }

    /**
     * Display string for a card's model row: task metadata first, then the
     * reconciled child row, then the session's concrete selection.
     */
    fun subagentModelDisplay(item: ConversationItem): String? {
        val pair = subagentModelMetaOf(item.toolCall()?.rawOutput())
            ?: childModelByItemId[item.id]
            ?: selectedModel
                ?.takeIf { it.providerId.isNotBlank() && it.modelId.isNotBlank() }
                ?.let { it.providerId to it.modelId }
            ?: return null
        return models.firstOrNull {
            it.providerId == pair.first && it.modelId == pair.second
        }?.name ?: "${pair.first}/${pair.second}"
    }

    /** Once-per-card debug hint when task metadata carries no model. */
    fun noteMissingSubagentModel(itemId: String) {
        if (missingSubagentModelLogged.add(itemId)) {
            log.debug("subagent card $itemId: no model in task metadata; model row hidden")
        }
    }

    /** Stops a running subagent; HTTP abort reaches child sessions, ACP cancel does not. */
    fun stopSubagent(childSessionId: String) {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || detached || project.isDisposed) return@executeOnPooledThread
            runCatching { service.abortSession(childSessionId) }
                .onFailure { log.debug("Failed to abort subagent $childSessionId", it) }
        }
    }

    /** All THINK cards of this session, in stream order. */
    fun subagentListItems(): List<ConversationItem> =
        conversationThread.items().filter { it.toolCall()?.kind() == ToolKind.THINK }

    private fun loadSubagentTranscript(childSessionId: String, title: String, silent: Boolean = false) {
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
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || project.isDisposed) return@executeOnPooledThread
            if (detached) {
                enqueueSessionUiUpdate {
                    subagentDetailStates[childSessionId]?.let { state ->
                        subagentDetailStates[childSessionId] = state.copy(loading = false)
                    }
                }
                return@executeOnPooledThread
            }
            val result = runCatching { service.sessionTranscript(childSessionId) }
                .onFailure { log.debug("Failed to load subagent transcript for $childSessionId", it) }
            enqueueSessionUiUpdate {
                val current = subagentDetailStates[childSessionId] ?: return@enqueueSessionUiUpdate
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
                        if (silent) current.copy(loading = false)
                        else current.copy(loading = false, error = it.message ?: it.javaClass.simpleName)
                    },
                )
                scheduleSubagentDetailsPolling()
            }
        }
    }

    /** Polls the visible running transcript and stops after its final read. */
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

    private fun error(key: String, e: Exception) =
        MyMessageBundle.message(key, errorMessage(e))

    fun dismissElicitation() {
        elicitationQuestions.dismiss()
    }

    fun openAiBenefits() {
        BrowserUtil.browse(resolveAiBenefitsUrl(System.getProperty("deveco.ai.benefits.url")))
    }

}


