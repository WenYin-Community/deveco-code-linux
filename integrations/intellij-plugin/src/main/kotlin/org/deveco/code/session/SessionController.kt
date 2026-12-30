package org.deveco.code.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.agentclientprotocol.model.*
import com.intellij.ide.SaveAndSyncHandler
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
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
import org.deveco.code.util.runInEdt
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.AcpSessionUpdate
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.command.SessionCommands
import org.deveco.code.session.SESSION_REFRESH_TOPIC
import org.deveco.code.session.SessionRefreshListener
import org.deveco.code.settings.SUGGESTED_PROMPTS_SETTINGS_TOPIC
import org.deveco.code.settings.SuggestedPromptsSettingsListener
import org.deveco.code.settings.SuggestedPromptsSettingsStore
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.PromptDelivery
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolChange
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.collectTurnAgentText
import org.deveco.code.session.model.conversation.isTodoTool
import org.deveco.code.session.model.conversation.isTurnBoundary
import org.deveco.code.session.model.conversation.latestReplyAnchor
import org.deveco.code.session.model.conversation.suggestionMessageIds
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.newTurnBoundary
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.model.conversation.toolItemFrom
import org.deveco.code.session.model.conversation.publishToolBusEvent
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.command.SkillExpansionIndex
import org.deveco.code.session.model.command.isEditDisabledSlashCommand
import org.deveco.code.session.model.SubagentStore
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.PROVISIONAL_ERROR_ID_PREFIX
import org.deveco.code.session.model.PermissionMode
import org.deveco.code.session.model.QueuedPrompt
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.SnapshotPlan
import org.deveco.code.session.model.hasVisibleUserParts
import org.deveco.code.session.model.command.slashCommandName
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.replay.ConversationLoader
import org.deveco.code.session.replay.ConversationReplay
import org.deveco.code.session.configuration.SessionOptions
import org.deveco.code.session.interaction.ElicitationQuestions
import org.deveco.code.session.interaction.PermissionRequests
import org.deveco.code.session.interaction.SessionInteractionHost
import org.deveco.code.session.ledger.ChangeCardLog
import org.deveco.code.session.ledger.FileChangeLedger
import org.deveco.code.session.ledger.LedgerCompensationException
import org.deveco.code.session.ledger.LedgerRestoreConflict
import org.deveco.code.session.ledger.MessageRestoreDisposition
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
import org.deveco.code.session.turn.TurnPromptListener
import org.deveco.code.session.turn.TurnWatchdog
import org.deveco.code.session.turn.TurnNoResponseListener
import org.deveco.code.session.turn.UnownedTerminalErrorHandler
import org.deveco.code.session.turn.publishTurnEvent
import org.deveco.code.session.turn.subscribeTurnEvents
import org.deveco.code.session.update.SessionUpdateQueue
import org.deveco.code.session.update.SessionUpdateRouter
import org.deveco.code.session.ui.messages.subagentCardTitle
import org.deveco.code.session.ui.subagentModelMetaOf
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val EDIT_ADMISSION_TIMEOUT_MS = 8_000L
private const val EDIT_ADMISSION_QUERY_ATTEMPTS = 5
private const val EDIT_ADMISSION_QUERY_DELAY_MS = 200L
private const val EDIT_ADMISSION_PAGE_SIZE = 20

/**
 * true = admission is proven; null = still uncertain. A missing message is
 * never a rejection because the ACP request may still be in flight. The exact
 * client message id is the only proof; a cleared backend revert may belong to
 * another prompt or a background operation.
 */
internal fun resolveEditAdmissionProof(
    messages: List<DevEcoHttpApi.SessionMessageTime>?,
    messageId: String,
): Boolean? = when {
    messages?.any { it.id == messageId } == true -> true
    else -> null
}

// The backend forwards this id as X-DevEco-Task, which rejects values longer
// than a normal msg_* id (30 chars).
internal fun newEditMessageId(): String =
    "msg_edit_" + UUID.randomUUID().toString().replace("-", "").take(16)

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

internal data class EditingPrompt(
    val sourceLocalId: String,
    val sourceServerId: String,
    val draft: PromptDraft,
)

/** Plugin-side prompt decorations removed by an edit, kept for failure compensation. */
private data class EditPromptArtifacts(
    val backendUserMsgCount: Int,
    val attachments: Map<Int, List<PromptPart>>,
    val fileRefs: Map<Int, List<FileReference>>,
    val originalTexts: Map<Int, String>,
    val interrupted: Set<Int>,
    val turnChanges: Map<Int, TurnChangeSnapshot>,
)

/**
 * A pending backend revert retained after a local send failure. Only the edit
 * that produced this revert may continue it; ordinary prompts must not consume
 * it implicitly because that would truncate the old conversation branch.
 */
private data class RetainedEditRevert(
    val sourceServerId: String,
)

/**
 * Ordinary sends are blocked while an edit is submitting/uncertain, or while a
 * backend revert is still pending. The edit's own send passes
 * `allowDuringEdit=true`; it is the only explicit flow allowed to consume the
 * pending revert.
 */
internal fun promptSendBlockedByEditState(
    editSubmitting: Boolean,
    editUncertain: Boolean,
    revertPending: Boolean,
    allowDuringEdit: Boolean,
): Boolean = !allowDuringEdit && (editSubmitting || editUncertain || revertPending)

/** A queued prompt must also wait until the edit state is resolved. */
internal fun pendingPromptSendBlockedByEditState(
    editSubmitting: Boolean,
    editUncertain: Boolean,
    revertPending: Boolean,
): Boolean = editSubmitting || editUncertain || revertPending

/**
 * A retained revert may only be resumed by the exact edit that created it.
 * Other edits and ordinary sends stay blocked until that edit finishes, or the
 * retained revert is safely released.
 */
internal fun retainedEditCanResume(
    editSubmitting: Boolean,
    editUncertain: Boolean,
    revertPending: Boolean,
    sourceServerId: String?,
    retainedSourceServerId: String?,
): Boolean = !editSubmitting && !editUncertain &&
    (!revertPending || (sourceServerId != null && sourceServerId == retainedSourceServerId))

/**
 * How a finished edit request that was never proven admitted settles.
 *
 * `RELEASE` requires the backend to confirm the revert is gone. A failed or
 * missing query is `UNKNOWN`: the revert stays retained so the user can retry
 * the query or explicitly give the edit up. An unknown state is never read as
 * "the revert still exists", and never as "it is gone".
 */
internal enum class EditRequestFinishedSettlement {
    RELEASE,
    KEEP_REVERT,
    UNKNOWN,
}

internal fun editRequestFinishedSettlement(
    accepted: Boolean?,
    hasRevert: Boolean?,
): EditRequestFinishedSettlement = when {
    accepted == true -> EditRequestFinishedSettlement.RELEASE
    hasRevert == false -> EditRequestFinishedSettlement.RELEASE
    hasRevert == true -> EditRequestFinishedSettlement.KEEP_REVERT
    else -> EditRequestFinishedSettlement.UNKNOWN
}

private class EditPromptException(message: String) : IllegalStateException(message)

private fun DevEcoHttpApi.SessionMessageTime.replayInvisibleUser(): Boolean =
    hasSubtaskPart || hasCompactionPart || (hasDebugStatePart && !hasTextPart)

@Suppress("TooManyFunctions")
internal class SessionController(
    initialSessionId: String,
    private val service: AcpClientService,
    private val modelStore: SessionModelStore,
    restoredState: SessionViewState?,
    internal val project: com.intellij.openapi.project.Project,
    inheritedMessages: Int? = null,
    private val background: Executor = Executor { ApplicationManager.getApplication().executeOnPooledThread(it) },
    private val fetchSuggestions: (String, String?, String, List<String>) -> List<String> = service::sessionSuggestions,
    private var onLoaded: (() -> Unit)? = null,
) {
    internal var onInheritedMessagesKnown: ((Int) -> Unit)? = null

    private val log = Logger.getInstance(SessionController::class.java)

    // The id the session was born with. Subagent children in the store register
    // under the owner id current at creation; disposal must release both this
    // and the current id, since editing a message can replace the latter.
    private val initialSessionId = initialSessionId

    // Mutable session ID: replaced when editing a message creates a new backend session.
    // @Volatile: written on the EDT, read by ACP notification threads in the update listener.
    @Volatile
    internal var sessionId: String = initialSessionId
    @Volatile
    internal var inheritedMessages: Int? = inheritedMessages
    internal var sideChat = inheritedMessages != null
    internal val isSideChat: Boolean get() = sideChat

    internal val chatSession = ChatSession(
        id = initialSessionId,
        initialStatusText = MyMessageBundle.message("session.status.loading"),
    )
    internal val conversationThread get() = chatSession.conversation

    val expandedThoughts = mutableStateMapOf<String, Boolean>()
    val expandedTools = mutableStateMapOf<String, Boolean>()
    private val permissionRequests by lazy {
        PermissionRequests(sessionContext, autoApprove = { permissionMode == PermissionMode.AUTO })
    }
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

    var editingPrompt by mutableStateOf<EditingPrompt?>(null)
        private set
    var editSubmitting by mutableStateOf(false)
        private set
    var revertPending by mutableStateOf(false)
        private set
    var editUncertain by mutableStateOf(false)
        private set

    @Volatile
    private var expectedEditMessageId: String? = null
    @Volatile
    private var editAdmission: CompletableFuture<String>? = null
    @Volatile
    private var retainedEditRevert: RetainedEditRevert? = null
    @Volatile
    private var editRequestFinishedFor: String? = null
    private val retainedEditFileOperation = org.deveco.code.session.ledger.RetainedEditOperation()
    private val uncertainEditSettlements = ConcurrentHashMap.newKeySet<String>()
    private val editReconcileScheduler = EditReconcileScheduler(
        runOnEdt = { action ->
            if (ApplicationManager.getApplication().isDispatchThread) action()
            else project.runInEdt(action)
        },
        reconcile = ::reconcileUncertainEdit,
    )

    /** Turns whose files are being written back by the changes card. */
    var undoingTurnPromptIds by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Serializes ledger restores with new prompts and message edits. */
    private val fileMutationInProgress = AtomicBoolean(false)

    /** Per-turn card errors stay next to the card the user clicked. */
    val turnChangeErrors = mutableStateMapOf<String, String>()

    private val turnChangesStorageListeners = CopyOnWriteArrayList<() -> Unit>()
    private val turnChangeLock = Any()

    /**
     * One-shot callback invoked on the EDT once the backend load completes, just before
     * [autoSendOnReady] so a caller can settle state ahead of the send. This is the only moment the
     * session's config options are known: a caller that wrote options before the tab opened — the
     * DevEco Studio bridge writes the mode before `session/load` can recompute it — needs it to sync
     * what the composer shows. Consumed once.
     */
    @Volatile
    var onReady: (() -> Unit)? = null

    var permissionMode by mutableStateOf(
        PermissionMode.entries.firstOrNull { it.id == restoredState?.permissionModeId }
            ?: PermissionMode.RECOMMENDED,
    )
        private set

    val queuedPrompts = mutableStateListOf<QueuedPrompt>()
    var queuedPromptToEdit by mutableStateOf<QueuedPrompt?>(null)
    private val queuedPromptSequence = AtomicLong()
    @Volatile
    private var dispatchingQueuedPrompt = false

    init {
        chatSession.updateLifecycle { it.copy(hasAttachedEditor = true) }
        restoredState?.let {
            expandedThoughts.putAll(it.expandedThoughts)
            expandedTools.putAll(it.expandedTools)
            chatSession.draft.text = it.draft
            it.promptParts.forEach(chatSession.draft::addContextPart)
            chatSession.draft.restoreTextOrder(it.textFollowsContext)
            queuedPrompts.addAll(it.queuedPrompts)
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
        initialEffortId = restoredState?.selectedEffortId,
        onEffortSelected = { id -> persistSessionConfiguration(effortId = id) },
        log = log,
    )
    val models get() = sessionOptions.models
    val selectedModel get() = sessionOptions.selectedModel
    val modes get() = sessionOptions.modes
    val selectedMode get() = sessionOptions.selectedMode
    val efforts get() = sessionOptions.efforts
    val selectedEffort get() = sessionOptions.selectedEffort
    val defaultEffortId get() = sessionOptions.defaultEffortId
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
    internal val isDisposed: Boolean get() = disposed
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
    // A detached controller keeps receiving live ACP updates. Only remember an
    // explicit catalog refresh that arrived while it had no UI; reattaching the
    // tab itself must not turn every switch into backend work.
    private val attachRefreshPending = AtomicBoolean(false)
    // Next-turn prompt suggestions rendered as clickable chips under the latest reply.
    var suggestedPrompts by mutableStateOf(emptyList<String>())
        private set
    private val suggestionGeneration = AtomicLong()
    // Latest assistant-text message id the current capsule belongs to; lets a
    // reattached tab reuse an up-to-date suggestion instead of requesting again.
    @Volatile
    private var suggestionAnchor: String? = null
    @Volatile
    private var pendingSuggestionAnchor: String? = null
    // Headless mode: the editor closed while a turn is in flight; the registry keeps
    // this controller alive so the response keeps streaming and persisting.
    internal val detached: Boolean get() = chatSession.lifecycle.isHeadless
    private val listener: (AcpSessionUpdate) -> Unit = { update -> sessionUpdateRouter.accept(update) }
    private val editTracker = ToolEditTracker(sessionId, project.basePath ?: "")
    internal val fileLedger = FileChangeLedger.forSession(
        project,
        sessionId,
        org.deveco.code.session.ledger.HttpFileCaptureSource(
            protocol = service::fileCaptureProtocol,
            receipts = service::fileCaptures,
            version = service::fileCaptureVersion,
        ),
    )
    private val sessionModulesDisposable = Disposer.newDisposable("DevEco session modules $sessionId")
    private val toolCallHost = object : ToolCallHost {
        override fun currentSessionId() = sessionId
        override fun replay() = sessionLoading
        override fun activityId() = conversationThread.interactionActivityId()
        override fun turnIdFor(itemId: String) = turnIdForToolItem(itemId)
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
        fileLedger = fileLedger,
        turnIdForItem = ::turnIdForToolItem,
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
    val subtaskCommandNames get() = sessionCommands.subtaskCommandNames()
    private val promptTurn: PromptTurn = PromptTurn(sessionContext, log)
    private val conversationReplay = ConversationReplay()
    private val conversationStream = ConversationStream(
        chatSession = chatSession,
        replay = conversationReplay,
        onDebugModeChanged = sessionCommands::setDebugModeActive,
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
        consumeOnReady = {
            val callback = onReady
            onReady = null
            { callback?.invoke(); dispatchNextQueuedPrompt() }
        },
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
        inheritedMessages = { inheritedMessages },
        isSideChat = { isSideChat },
    )
    private val conversationReset = ConversationReset(
        chatSession = chatSession,
        clearConversationThread = { conversationThread.restore(emptyList()) },
        cancelPermissionRequests = permissionRequests::cancelPending,
        cancelElicitationQuestions = elicitationQuestions::cancelPending,
        clearTokenUsage = {
            conversationThread.tokenUsage.clear()
        },
        clearEditTracker = editTracker::clear,
        stopPromptWatchdog = {},
        resetConversationLoader = {
            conversationLoader.onConversationCleared()
        },
        resetSessionStatus = chatSession.status::resetConversation,
    )
    private val messageBusConnection = project.messageBus.connect()
    private val suggestionsSettingsConnection =
        ApplicationManager.getApplication().messageBus.connect(sessionModulesDisposable)
    private val permissionHandler = permissionRequests.handler
    private val elicitationHandler = elicitationQuestions.handler

    private val runningListener: () -> Unit = {
        project.runInEdt {
            serverTurn = service.hasServerTurn(sessionId)
            // A stopped server-driven turn never passes through the local
            // onDone; release the stopping state once it disappears. Local
            // turns settle through onDone instead (responding still true here).
            if (!serverTurn && !responding) {
                stopping = false
                dispatchNextQueuedPrompt()
            }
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
            // A headless cached controller has no UI to update; catch up once on the
            // next attach instead of hammering the backend for every hidden switch.
            if (detached) {
                attachRefreshPending.set(true)
                return@SessionRefreshListener
            }
            refreshCommands()
            sessionOptions.refreshModels()
        })
        suggestionsSettingsConnection.subscribe(SUGGESTED_PROMPTS_SETTINGS_TOPIC, SuggestedPromptsSettingsListener { enabled ->
            // The settings switch changed while this session is open: clear a
            // visible capsule immediately, or request one for the current reply
            // when re-enabled. On the EDT like requestSuggestedPrompts itself.
            project.runInEdt {
                if (disposed) return@runInEdt
                if (enabled) requestSuggestedPrompts() else clearSuggestedPrompts()
            }
        })
        background.execute { loadSession() }
    }

    fun stopSession() {
        clearSuggestedPrompts()
        promptTurn.stop()
        // 清空当前会话待处理的授权请求
        permissionRequests.cancelPending()
        elicitationQuestions.cancelPending()
    }

    private fun turnIdForToolItem(itemId: String): String? {
        val cards = conversationThread.items().toList()
        val index = cards.indexOfFirst { it.id == itemId }
        if (index < 0) return null
        for (cursor in index - 1 downTo 0) {
            val prompt = cards[cursor] as? ConversationItem.User ?: continue
            if (prompt.internalOnly) continue
            return conversationThread.sourceMessageId(prompt)?.takeIf { it.isNotBlank() }
        }
        return null
    }

    fun canEditPrompt(prompt: ConversationItem.User): Boolean {
        if (prompt.internalOnly) return false
        if (prompt.text.isBlank() && prompt.attachments.isEmpty() && prompt.fileReferences.isEmpty()) {
            return false
        }
        if (!ready || sessionLoading) return false
        if (memoryLimitReached || disposed) return false
        if (editSubmitting || isTurnActive || serverTurn) return false
        if (isSideChat) return false
        if (chatSession.pendingPromptDraft != null) return false
        if (revertPending) return false
        if (editUncertain) return false
        if (editingPrompt?.sourceLocalId?.let { it != prompt.id } == true) return false
        if (conversationThread.sourceMessageId(prompt).isNullOrBlank()) return false
        return true
    }

    fun canSubmitEditPrompt(): Boolean {
        val edit = editingPrompt ?: return false
        if (editSubmitting) return false
        if (!ready || sessionLoading) return false
        if (memoryLimitReached || disposed) return false
        if (isTurnActive || serverTurn) return false
        if (isSideChat) return false
        if (chatSession.pendingPromptDraft != null) return false
        if (isEditDisabledSlashCommand(edit.draft.text)) return false
        if (edit.draft.unsupportedAttachmentAdvice() != null) return false
        if (revertPending && edit.sourceServerId != retainedEditRevert?.sourceServerId) {
            return false
        }
        if (editUncertain) return false
        return edit.draft.hasContent
    }

    fun beginEditPrompt(prompt: ConversationItem.User) {
        if (!canEditPrompt(prompt)) return
        val sourceServerId = conversationThread.sourceMessageId(prompt)?.takeUnless { it.isBlank() } ?: return
        editingPrompt = EditingPrompt(
            sourceLocalId = prompt.id,
            sourceServerId = sourceServerId,
            draft = PromptDraft().apply { restoreForEdit(prompt.input.prompt) },
        )
        editUncertain = false
    }

    fun cancelEditPrompt() {
        if (editingPrompt == null || editSubmitting) return
        if (editUncertain) {
            editingPrompt = null
            DevEcoSessionActions.forProject(project).refreshUi()
            return
        }
        val retained = retainedEditRevert
        if (revertPending) {
            if (retained == null || retained.sourceServerId != editingPrompt?.sourceServerId) return
            editSubmitting = true
            ApplicationManager.getApplication().executeOnPooledThread {
                val failure = clearConversationOnlyRevert(retained.sourceServerId)
                project.runInEdt {
                    if (disposed) return@runInEdt
                    editSubmitting = false
                    if (failure != null) {
                        log.warn("Failed to cancel edit revert for $sessionId", failure)
                    } else {
                        retainedEditFileOperation.complete(fileLedger::resolveMessageRestoreOperation)
                        editReconcileScheduler.stop()
                        editingPrompt = null
                        editUncertain = false
                        revertPending = false
                        retainedEditRevert = null
                        expectedEditMessageId = null
                        editAdmission = null
                        editRequestFinishedFor = null
                        DevEcoSessionActions.forProject(project).refreshUi()
                    }
                }
            }
            return
        }
        editingPrompt = null
        editUncertain = false
        expectedEditMessageId = null
        editAdmission = null
        editRequestFinishedFor = null
        retainedEditRevert = null
    }

    fun previewEditedPromptRestore(expectedSourceServerId: String? = null): EditPromptRestorePreview? {
        val edit = editingPrompt ?: return null
        if (expectedSourceServerId != null && edit.sourceServerId != expectedSourceServerId) return null
        if (editSubmitting || disposed) return null
        val sourceServerId = edit.sourceServerId
        return runCatching {
            val plan = fileLedger.prepareMessageRestore(
                parentBranchId = fileLedger.activeBranchId(),
                messageId = sourceServerId,
                turnId = sourceServerId,
            )
            val candidatePaths = plan.items
                .filter { it.disposition != MessageRestoreDisposition.UNCHANGED }
                .map { it.pathRaw }
            buildEditPromptRestorePreview(
                sourceServerId = sourceServerId,
                plan = plan,
                unsavedPaths = unsavedLedgerPaths(candidatePaths),
                workingDirectory = project.basePath?.let(Path::of),
            )
        }.getOrElse { failure ->
            log.warn("Failed to preview file restore for edited prompt in $sessionId", failure)
            EditPromptRestorePreview(sourceServerId, EditPromptRestoreKind.BLOCKED, emptyList())
        }
    }

    /**
     * Reverts the conversation at the edited prompt, optionally restores the
     * ledger boundary, then sends the new prompt in the same session.
     */
    fun submitEditedPrompt(confirmed: EditPromptRestorePreview? = null): Boolean {
        val edit = editingPrompt ?: return false
        if (confirmed != null && confirmed.sourceServerId != edit.sourceServerId) return false
        if (!canSubmitEditPrompt()) return false
        if (fileMutationInProgress.get()) return false
        if (isEditDisabledSlashCommand(edit.draft.text)) return false
        if (edit.draft.unsupportedAttachmentAdvice() != null) return false
        if (chatSession.pendingPromptDraft != null) return false
        val retained = retainedEditRevert
        val reuseRetainedRevert = revertPending &&
            retained != null &&
            retained.sourceServerId == edit.sourceServerId
        if (revertPending && !reuseRetainedRevert) return false
        if (!edit.draft.hasContent) return false
        val source = conversationThread.items().firstOrNull { it.id == edit.sourceLocalId } as? ConversationItem.User
            ?: return false
        val localBefore = conversationThread.items().toList()
        val ordinal = localBefore.asSequence()
            .filterIsInstance<ConversationItem.User>()
            .filterNot { it.internalOnly }
            .indexOfFirst { item ->
                item.id == source.id ||
                    conversationThread.sourceMessageId(item) == edit.sourceServerId
            }
        if (ordinal < 0) return false
        val restoreParentBranchId = fileLedger.activeBranchId()
        val restorePlan = try {
            fileLedger.prepareMessageRestore(
                parentBranchId = restoreParentBranchId,
                messageId = edit.sourceServerId,
                turnId = edit.sourceServerId,
            )
        } catch (failure: Exception) {
            log.warn("Failed to prepare file restore for edited prompt in $sessionId", failure)
            null
        }
        val revertFiles = confirmed?.kind != EditPromptRestoreKind.BLOCKED &&
            restorePlan?.actions?.isNotEmpty() == true
        editUncertain = false
        editRequestFinishedFor = null
        editSubmitting = true
        val messageId = newEditMessageId()
        val admission = CompletableFuture<String>()
        val requestFinished = CompletableFuture<Unit>()
        expectedEditMessageId = messageId
        editAdmission = admission
        ApplicationManager.getApplication().executeOnPooledThread {
            var promptAccepted = false
            var promptSent = false
            var artifactsBackup: EditPromptArtifacts? = null
            var revertApplied = false
            var preexistingBackendRevert = false
            var restoredFiles: org.deveco.code.session.ledger.LedgerRestoreReceipt? = null
            var editBranchId: String? = null
            var fileRollbackResult: Boolean? = null
            var heldFileLocks: AutoCloseable? = null
            var messageOperationId: String? = null
            var retainFileLocks = false
            fun rollbackFiles(): Boolean {
                fileRollbackResult?.let { return it }
                val receipt = restoredFiles
                if (receipt != null && !fileLedger.rollback(receipt, locksHeld = true) { write ->
                        runLedgerFileWrite(receipt.applied.map { it.path }) { write() }
                    }
                ) {
                    fileRollbackResult = false
                    return false
                }
                editBranchId?.let { fileLedger.activateBranch(restoreParentBranchId) }
                fileRollbackResult = true
                return true
            }
            fun discardSkippedFiles() {
                heldFileLocks?.close()
                heldFileLocks = null
                messageOperationId?.let(fileLedger::resolveMessageRestoreOperation)
                messageOperationId = null
                editBranchId?.let(fileLedger::activateBranch)
                restoredFiles = null
            }
            try {
                if (!reuseRetainedRevert) {
                    if (service.sessionHasRevert(sessionId) == true) {
                        preexistingBackendRevert = true
                        throw EditPromptException("A backend revert is already pending")
                    }
                }
                if (restorePlan != null) {
                    try {
                        val restoreHint = fileLedger.prepareMessageRestore(
                            parentBranchId = restorePlan.parentBranchId,
                            messageId = restorePlan.messageId,
                            turnId = restorePlan.messageId,
                        )
                        val lockedRestore = if (revertFiles) {
                            org.deveco.code.session.ledger.LedgerPlanLocks.acquire(
                                initial = restoreHint,
                                paths = { it.actions.map { action -> action.path } },
                            ) {
                                fileLedger.prepareMessageRestore(
                                    parentBranchId = restorePlan.parentBranchId,
                                    messageId = restorePlan.messageId,
                                    turnId = restorePlan.messageId,
                                )
                            }
                        } else {
                            org.deveco.code.session.ledger.LockedLedgerPlan(
                                restoreHint,
                                org.deveco.code.session.ledger.PathMutationLocks.hold(emptyList()),
                            )
                        }
                        heldFileLocks = lockedRestore.locks
                        val latestRestore = lockedRestore.value
                        if (revertFiles && latestRestore.actions.isNotEmpty()) {
                            messageOperationId = fileLedger.beginMessageRestoreOperation(latestRestore)
                        }
                        val newEditBranch = fileLedger.forkForMessageRestore(latestRestore)
                        editBranchId = newEditBranch
                        fileLedger.markMessage(newEditBranch, messageId)
                        if (revertFiles && latestRestore.actions.isNotEmpty()) {
                            ensureNoUnsavedLedgerPaths(latestRestore.actions.map { it.pathRaw })
                            restoredFiles = fileLedger.applyMessageRestore(
                                latestRestore,
                                newEditBranch,
                                locksHeld = true,
                            ) { write ->
                                runLedgerFileWrite(latestRestore.actions.map { it.path }) { write() }
                            }
                        }
                    } catch (failure: Exception) {
                        if (failure is LedgerCompensationException) throw failure
                        log.warn("Skipped file restore for edited prompt in $sessionId", failure)
                        if (editBranchId == null) {
                            try {
                                val branch = fileLedger.forkForMessageRestore(restorePlan)
                                editBranchId = branch
                                fileLedger.markMessage(branch, messageId)
                            } catch (metadataFailure: Exception) {
                                log.warn(
                                    "Failed to preserve the edited conversation boundary in $sessionId",
                                    metadataFailure,
                                )
                            }
                        }
                        discardSkippedFiles()
                    }
                }
                if (!reuseRetainedRevert) {
                    revertConversationOnly(edit.sourceServerId)
                    revertApplied = true
                    project.runInEdt {
                        if (disposed) return@runInEdt
                        revertPending = true
                    }
                    retainedEditRevert = RetainedEditRevert(edit.sourceServerId)
                }
                artifactsBackup = clearEditedPromptArtifacts(ordinal)

                if (disposed || project.isDisposed) {
                    rollbackFiles()
                    restoreEditAfterRejected(
                        cards = localBefore,
                        artifacts = artifactsBackup,
                    )
                    return@executeOnPooledThread
                }
                val sent = AtomicBoolean(false)
                ApplicationManager.getApplication().invokeAndWait({
                    if (disposed || project.isDisposed) return@invokeAndWait
                    conversationLoader.invalidateSnapshots()
                    removeLocalPromptAndLater(source)
                    notifyTurnChangesStorageChanged()
                    sent.set(
                        runCatching {
                            sendPromptInternal(
                                draft = edit.draft.detachedCopy(),
                                messageId = messageId,
                                allowDuringEdit = true,
                                onRequestFinished = {
                                    handleEditRequestFinished(messageId, requestFinished)
                                },
                            )
                        }
                            .getOrDefault(false),
                    )
                }, ModalityState.any())

                promptSent = sent.get()
                if (!promptSent) {
                    val rollbackOk = rollbackFiles()
                    if (!rollbackOk) {
                        retainFileLocks = heldFileLocks != null || messageOperationId != null
                        log.warn("Failed to compensate files after a rejected edit for $sessionId")
                    }
                    restoreEditAfterRejected(
                        localBefore,
                        artifactsBackup,
                        resolveFileOperation = rollbackOk,
                    )
                    return@executeOnPooledThread
                }
                if (awaitEditAdmission(admission, messageId, requestFinished) == true) {
                    promptAccepted = true
                    project.runInEdt {
                        if (disposed) return@runInEdt
                        editingPrompt = null
                        expectedEditMessageId = null
                        editAdmission = null
                        retainedEditRevert = null
                        editRequestFinishedFor = null
                        revertPending = false
                        editUncertain = false
                        editSubmitting = false
                        DevEcoSessionActions.forProject(project).refreshUi()
                    }
                } else {
                    retainFileLocks = heldFileLocks != null
                    project.runInEdt {
                        if (disposed) return@runInEdt
                        // The prompt may have reached the backend. Refresh from the
                        // server instead of guessing: no file or metadata rollback.
                        conversationLoader.invalidateSnapshots()
                        conversationLoader.refreshSnapshot("edit-uncertain")
                        editSubmitting = false
                        editUncertain = true
                        revertPending = true
                        if (retainedEditRevert == null) {
                            retainedEditRevert = RetainedEditRevert(edit.sourceServerId)
                        }
                        observeLateEditAdmission(admission, messageId)
                        settleUncertainEditIfRequestFinished(messageId)
                        editReconcileScheduler.start(messageId)
                        DevEcoSessionActions.forProject(project).refreshUi()
                    }
                }
            } catch (failure: Throwable) {
                log.warn("Failed to submit edited prompt for $sessionId", failure)
                if (!promptSent) rollbackFiles()
                if (promptSent && !promptAccepted ||
                    fileRollbackResult == false ||
                    failure is LedgerCompensationException
                ) {
                    retainFileLocks = heldFileLocks != null
                }
                if (!promptSent) {
                    if (!revertApplied && !reuseRetainedRevert) {
                        project.runInEdt {
                            if (disposed) return@runInEdt
                            editSubmitting = false
                            editUncertain = false
                            if (preexistingBackendRevert) {
                                revertPending = true
                            }
                        }
                        return@executeOnPooledThread
                    }
                    restoreEditAfterRejected(
                        localBefore,
                        artifactsBackup,
                        resolveFileOperation = fileRollbackResult != false,
                    )
                } else {
                    // The local turn was admitted, so the ACP prompt may already
                    // have reached the backend. Never roll files or old messages
                    // back without a confirmed non-admission.
                    project.runInEdt {
                        if (disposed) return@runInEdt
                        editSubmitting = false
                        revertPending = !promptAccepted
                        conversationLoader.invalidateSnapshots()
                        if (promptAccepted) {
                            retainedEditFileOperation.complete(fileLedger::resolveMessageRestoreOperation)
                            editingPrompt = null
                            editUncertain = false
                            expectedEditMessageId = null
                            editAdmission = null
                            retainedEditRevert = null
                            editRequestFinishedFor = null
                        } else {
                            editUncertain = true
                            if (retainedEditRevert == null) {
                                retainedEditRevert = RetainedEditRevert(edit.sourceServerId)
                            }
                            conversationLoader.refreshSnapshot("edit-uncertain")
                            observeLateEditAdmission(admission, messageId)
                            settleUncertainEditIfRequestFinished(messageId)
                            editReconcileScheduler.start(messageId)
                        }
                        DevEcoSessionActions.forProject(project).refreshUi()
                    }
                }
            } finally {
                val locks = heldFileLocks
                val opId = messageOperationId
                heldFileLocks = null
                messageOperationId = null
                if (locks != null || opId != null) {
                    if (retainFileLocks) {
                        project.runInEdt {
                            if (disposed) {
                                locks?.close()
                            } else {
                                retainedEditFileOperation.retain(locks, opId)
                            }
                        }
                    } else {
                        locks?.close()
                        if (fileRollbackResult != false) {
                            opId?.let(fileLedger::resolveMessageRestoreOperation)
                        }
                    }
                }
            }
        }
        return true
    }

    /**
     * The admission signal is emitted after the backend persisted the new user
     * message. Without it, only a bounded lookup may prove acceptance; a lookup
     * that sees no new message is uncertain, never a rejection.
     */
    private fun awaitEditAdmission(
        admission: CompletableFuture<String>,
        messageId: String,
        requestFinished: CompletableFuture<Unit>,
    ): Boolean? {
        if (disposed || project.isDisposed) return null
        return try {
            CompletableFuture.anyOf(admission, requestFinished)
                .get(EDIT_ADMISSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (admission.isDone && !admission.isCompletedExceptionally && !admission.isCancelled) true else null
        } catch (_: java.util.concurrent.TimeoutException) {
            queryPromptAccepted(messageId)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * true=found, null=not proven. A missing message after retries is deliberately
     * not a rejection: the ACP request may still be in flight. Only the exact
     * client message id proves this edit was admitted; a missing backend revert
     * can also be the result of another prompt or an external cleanup.
     */
    private fun queryPromptAccepted(messageId: String): Boolean? {
        repeat(EDIT_ADMISSION_QUERY_ATTEMPTS) { attempt ->
            if (disposed || project.isDisposed) return null
            val messages = runCatching {
                service.sessionMessagesOrNull(sessionId, EDIT_ADMISSION_PAGE_SIZE)
            }.getOrNull()
            if (resolveEditAdmissionProof(messages, messageId) == true) return true
            if (attempt < EDIT_ADMISSION_QUERY_ATTEMPTS - 1) {
                if (disposed || project.isDisposed) return null
                runCatching { Thread.sleep(EDIT_ADMISSION_QUERY_DELAY_MS) }
                    .onFailure {
                        Thread.currentThread().interrupt()
                        return null
                    }
            }
        }
        return null
    }

    private fun handleEditAdmission(messageId: String) {
        if (messageId != expectedEditMessageId) return
        editAdmission?.complete(messageId)
    }

    /**
     * A timeout is not a rejection. The ACP admission can arrive after the
     * bounded lookup, so keep the exact expected id and clear the uncertainty
     * only when that id is actually admitted.
     */
    private fun observeLateEditAdmission(
        admission: CompletableFuture<String>,
        messageId: String,
    ) {
        admission.whenComplete { acceptedId, failure ->
            if (failure != null || acceptedId != messageId || disposed) return@whenComplete
            completeUncertainEdit(messageId, "edit-admission-late")
        }
    }

    /**
     * The ACP request has reached its terminal callback. If the exact admission
     * still cannot be proven after a bounded lookup, leave the uncertain state
     * without touching files or metadata: a missing revert query result keeps
     * the retained-revert guard, while an explicit `false` releases it.
     */
    private fun handleEditRequestFinished(
        messageId: String,
        requestFinished: CompletableFuture<Unit>,
    ) {
        if (expectedEditMessageId != messageId) return
        editRequestFinishedFor = messageId
        // Wake the timed admission wait immediately, but leave the admission
        // future intact so a late exact event can still complete the edit.
        requestFinished.complete(Unit)
        project.runInEdt {
            if (!disposed && editUncertain && expectedEditMessageId == messageId) {
                settleUncertainEditIfRequestFinished(messageId)
            }
        }
    }

    private fun settleUncertainEditIfRequestFinished(messageId: String) {
        if (editRequestFinishedFor != messageId) return
        reconcileUncertainEdit(messageId) {}
    }

    private fun reconcileUncertainEdit(messageId: String, completed: () -> Unit) {
        if (disposed || project.isDisposed || !editUncertain || expectedEditMessageId != messageId) {
            completed()
            return
        }
        if (!uncertainEditSettlements.add(messageId)) {
            completed()
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val accepted = queryPromptAccepted(messageId)
            val hasRevert = if (accepted == true) {
                null
            } else {
                runCatching { service.sessionHasRevert(sessionId) }.getOrNull()
            }
            project.runInEdt {
                uncertainEditSettlements.remove(messageId)
                if (!disposed && expectedEditMessageId == messageId) {
                    applyEditRequestFinishedSettlement(
                        messageId = messageId,
                        accepted = accepted,
                        hasRevert = hasRevert,
                        onlyWhenUncertain = true,
                    )
                }
                completed()
            }
        }
    }

    /**
     * Converges the local edit state from a finished request's query results.
     *
     * Proven admission completes the edit. A backend that confirms the revert
     * is gone releases the lock. Anything else keeps a retained revert whose
     * owner is the edit being edited, so the background reconciler can query
     * again without touching files or discarding the backend state.
     */
    private fun applyEditRequestFinishedSettlement(
        messageId: String?,
        accepted: Boolean?,
        hasRevert: Boolean?,
        onlyWhenUncertain: Boolean,
    ) {
        if (disposed || expectedEditMessageId != messageId) return
        if (accepted == true) {
            val admitted = messageId ?: return
            editAdmission?.complete(admitted)
            if (editUncertain) {
                completeUncertainEditNow(admitted, "edit-admission-finished")
            } else {
                clearRetainedEditRevert("edit-reconcile-accepted")
            }
            return
        }
        if (onlyWhenUncertain && !editUncertain) return
        editSubmitting = false
        val settlement = editRequestFinishedSettlement(accepted, hasRevert)
        if (settlement == EditRequestFinishedSettlement.RELEASE) {
            editUncertain = false
            clearRetainedEditRevert("edit-request-finished")
            return
        }
        editUncertain = true
        val owner = retainedEditRevert
            ?: editingPrompt?.let { edit ->
                RetainedEditRevert(edit.sourceServerId)
            }
        if (owner == null) {
            // A pending revert without an owner can never be retried or
            // abandoned, so it is never written.
            log.error(
                "Edit request finished without an owner for the pending revert: " +
                    "sessionId=$sessionId, messageId=$messageId",
            )
            DevEcoSessionActions.forProject(project).refreshUi()
            return
        }
        expectedEditMessageId = messageId
        editAdmission = null
        editRequestFinishedFor = null
        retainedEditRevert = owner
        revertPending = true
        conversationLoader.invalidateSnapshots()
        conversationLoader.refreshSnapshot("edit-request-finished")
        DevEcoSessionActions.forProject(project).refreshUi()
    }

    /** The backend confirmed the revert is gone; local state may unlock. */
    private fun clearRetainedEditRevert(refreshReason: String) {
        editReconcileScheduler.stop()
        retainedEditFileOperation.complete(fileLedger::resolveMessageRestoreOperation)
        editingPrompt = null
        revertPending = false
        editUncertain = false
        retainedEditRevert = null
        expectedEditMessageId = null
        editAdmission = null
        editRequestFinishedFor = null
        conversationLoader.invalidateSnapshots()
        conversationLoader.refreshSnapshot(refreshReason)
        DevEcoSessionActions.forProject(project).refreshUi()
    }

    private fun completeUncertainEdit(messageId: String, refreshReason: String) {
        project.runInEdt {
            completeUncertainEditNow(messageId, refreshReason)
        }
    }

    private fun completeUncertainEditNow(messageId: String, refreshReason: String) {
        if (disposed || !editUncertain || expectedEditMessageId != messageId) return
        editReconcileScheduler.stop()
        uncertainEditSettlements.remove(messageId)
        retainedEditFileOperation.complete(fileLedger::resolveMessageRestoreOperation)
        editingPrompt = null
        expectedEditMessageId = null
        editAdmission = null
        retainedEditRevert = null
        editRequestFinishedFor = null
        editSubmitting = false
        editUncertain = false
        revertPending = false
        conversationLoader.invalidateSnapshots()
        conversationLoader.refreshSnapshot(refreshReason)
        DevEcoSessionActions.forProject(project).refreshUi()
    }

    /** Restores only local conversation state after a send was not admitted. */
    private fun restoreEditAfterRejected(
        cards: List<ConversationItem>,
        artifacts: EditPromptArtifacts?,
        resolveFileOperation: Boolean = true,
    ) {
        rollbackRejectedEdit(cards, artifacts, resolveFileOperation)
    }

    /** Clears an owned message-only revert and restores local rows. */
    private fun rollbackRejectedEdit(
        cards: List<ConversationItem>,
        artifacts: EditPromptArtifacts?,
        resolveFileOperation: Boolean = true,
    ) {
        val owner = editingPrompt?.let { edit ->
            RetainedEditRevert(edit.sourceServerId)
        }
        if (owner == null) {
            log.error(
                "Rejected edit has no owner for a pending revert: sessionId=$sessionId",
            )
            restoreLocalEditState(
                cards = cards,
                artifacts = artifacts,
                uncertain = false,
                keepRevert = false,
                refresh = true,
                resolveFileOperation = resolveFileOperation,
            )
            return
        }
        retainedEditRevert = owner
        val unrevertFailure = clearConversationOnlyRevert(owner.sourceServerId)
        if (unrevertFailure != null) {
            log.warn("Failed to clear edit revert for $sessionId", unrevertFailure)
            restoreLocalEditState(
                cards = cards,
                artifacts = artifacts,
                uncertain = false,
                keepRevert = true,
                refresh = true,
                resolveFileOperation = resolveFileOperation,
            )
            return
        }
        restoreLocalEditState(
            cards = cards,
            artifacts = artifacts,
            uncertain = false,
            keepRevert = false,
            refresh = false,
            resolveFileOperation = resolveFileOperation,
        )
    }

    /** Creates or replaces the edit boundary without a file range. */
    private fun revertConversationOnly(messageId: String): DevEcoHttpApi.RevertResult {
        val result = service.revertMessage(
            sessionId = sessionId,
            messageId = messageId,
            skipFiles = true,
        )
        if (!result.applied) throw EditPromptException("The backend did not apply the edit revert")
        return result
    }

    /**
     * Normalizes a legacy or retained pending revert to a message-only boundary
     * before clearing it, so `unrevert` cannot restore workspace files.
     */
    private fun clearConversationOnlyRevert(sourceServerId: String): Throwable? =
        runCatching {
            revertConversationOnly(sourceServerId)
            service.unrevertSession(sessionId)
        }.exceptionOrNull()

    private fun restoreLocalEditState(
        cards: List<ConversationItem>,
        artifacts: EditPromptArtifacts?,
        uncertain: Boolean,
        keepRevert: Boolean,
        refresh: Boolean,
        resolveFileOperation: Boolean = true,
    ) {
        if (disposed || project.isDisposed) {
            // The project is closing, but the metadata file is still shared
            // state and must not be left truncated.
            artifacts?.let { backup ->
                runCatching { restoreEditPromptArtifacts(backup) }
                    .onFailure { log.warn("Failed to restore edit artifacts for $sessionId", it) }
            }
            return
        }
        project.runInEdt {
            if (disposed) return@runInEdt
            // Guard at the single EDT write point: a pending revert without the
            // edit that owns it can never be retried, resumed or abandoned, so
            // it must not be written in the first place.
            val owner = retainedEditRevert
            if (keepRevert && owner?.sourceServerId != editingPrompt?.sourceServerId) {
                log.error(
                    "Refusing to write an unowned pending revert: sessionId=$sessionId, " +
                        "owner=${owner?.sourceServerId}, editing=${editingPrompt?.sourceServerId}",
                )
                conversationThread.restore(cards)
                artifacts?.let { backup ->
                    runCatching { restoreEditPromptArtifacts(backup) }
                        .onFailure { log.warn("Failed to restore edit artifacts for $sessionId", it) }
                }
                conversationLoader.invalidateSnapshots()
                conversationLoader.refreshSnapshot("edit-local-rejected")
                editSubmitting = false
                revertPending = false
                editUncertain = false
                editReconcileScheduler.stop()
                expectedEditMessageId = null
                editAdmission = null
                editRequestFinishedFor = null
                DevEcoSessionActions.forProject(project).refreshUi()
                return@runInEdt
            }
            conversationThread.restore(cards)
            artifacts?.let { backup ->
                runCatching { restoreEditPromptArtifacts(backup) }
                    .onFailure { log.warn("Failed to restore edit artifacts for $sessionId", it) }
            }
            conversationLoader.invalidateSnapshots()
            if (refresh) conversationLoader.refreshSnapshot("edit-local-rejected")
            editSubmitting = false
            revertPending = keepRevert
            editUncertain = uncertain
            expectedEditMessageId = null
            editAdmission = null
            if (!keepRevert) {
                editReconcileScheduler.stop()
                retainedEditRevert = null
                editRequestFinishedFor = null
                if (resolveFileOperation) {
                    retainedEditFileOperation.complete(fileLedger::resolveMessageRestoreOperation)
                }
            }
            DevEcoSessionActions.forProject(project).refreshUi()
        }
    }

    /**
     * Clears decorations for the edited prompt and everything after it. The
     * returned snapshot lets a failed resend put them back; the new prompt
     * registers its own decorations after this call, at the same ordinal.
     */
    private fun clearEditedPromptArtifacts(targetOrdinal: Int): EditPromptArtifacts {
        val backup = EditPromptArtifacts(
            backendUserMsgCount = SessionStorage.getBackendUserMsgCount(project, sessionId),
            attachments = SessionStorage.loadAttachmentsByIndex(project, sessionId),
            fileRefs = SessionStorage.loadFileRefsByIndex(project, sessionId),
            originalTexts = SessionStorage.loadOriginalTexts(project, sessionId),
            interrupted = SessionStorage.loadInterruptedIndices(project, sessionId),
            turnChanges = SessionStorage.loadTurnChanges(project, sessionId),
        )
        try {
            SessionStorage.setBackendUserMsgCount(project, sessionId, targetOrdinal)
            discardPromptArtifactsFrom(targetOrdinal)
            SessionStorage.saveInterruptedIndices(project, sessionId, backup.interrupted.filterTo(mutableSetOf()) {
                it < targetOrdinal
            })
            truncateTurnChanges(targetOrdinal)
            return backup
        } catch (failure: Throwable) {
            restoreEditPromptArtifacts(backup)
            throw failure
        }
    }

    private fun restoreEditPromptArtifacts(backup: EditPromptArtifacts) {
        SessionStorage.setBackendUserMsgCount(project, sessionId, backup.backendUserMsgCount)
        SessionStorage.saveAttachments(project, sessionId, backup.attachments)
        SessionStorage.saveFileRefs(project, sessionId, backup.fileRefs)
        SessionStorage.saveOriginalTexts(project, sessionId, backup.originalTexts)
        SessionStorage.saveInterruptedIndices(project, sessionId, backup.interrupted)
        replaceTurnChanges(backup.turnChanges)
    }

    fun addTurnChangesStorageListener(listener: () -> Unit) {
        turnChangesStorageListeners.add(listener)
    }

    fun removeTurnChangesStorageListener(listener: () -> Unit) {
        turnChangesStorageListeners.remove(listener)
    }

    /** Authoritative read; callers must not keep this as a second writable map. */
    internal fun loadTurnChanges(): Map<Int, TurnChangeSnapshot> = synchronized(turnChangeLock) {
        SessionStorage.loadTurnChanges(project, sessionId)
    }

    /**
     * Persists one completed turn. A card the user already reverted wins over a
     * late capture, so an in-flight turn finish cannot resurrect the after side.
     */
    internal fun storeTurnChangeSnapshotIfUnchanged(
        expected: Map<Int, TurnChangeSnapshot>,
        ordinal: Int,
        snapshot: TurnChangeSnapshot,
    ): Boolean {
        if (ordinal < 0) return false
        val changed = synchronized(turnChangeLock) {
            val current = SessionStorage.loadTurnChanges(project, sessionId)
            if (current != expected) return false
            if (current[ordinal]?.undone == true) return false
            val next = current + (ordinal to snapshot)
            if (next == current) return false
            SessionStorage.saveTurnChanges(project, sessionId, next)
            true
        }
        if (changed) notifyTurnChangesStorageChanged()
        return changed
    }

    /**
     * Applies a panel-side repair only when nobody changed the file after the
     * panel read it. This prevents an edit truncation or an undo from being
     * overwritten by the panel's stale whole-map copy.
     */
    internal fun replaceTurnChangesIfUnchanged(
        expected: Map<Int, TurnChangeSnapshot>,
        next: Map<Int, TurnChangeSnapshot>,
    ): Boolean {
        val changed = synchronized(turnChangeLock) {
            val current = SessionStorage.loadTurnChanges(project, sessionId)
            if (current != expected || current == next) return false
            SessionStorage.saveTurnChanges(project, sessionId, next)
            true
        }
        if (changed) notifyTurnChangesStorageChanged()
        return changed
    }

    /** Compensation-only replacement of an edit's own backup. */
    private fun replaceTurnChanges(next: Map<Int, TurnChangeSnapshot>) {
        synchronized(turnChangeLock) {
            SessionStorage.saveTurnChanges(project, sessionId, next)
        }
        notifyTurnChangesStorageChanged()
    }

    private fun truncateTurnChanges(targetOrdinal: Int): Map<Int, TurnChangeSnapshot> {
        val backup = synchronized(turnChangeLock) {
            val current = SessionStorage.loadTurnChanges(project, sessionId)
            val next = current.filterKeys { it < targetOrdinal }
            if (next != current) SessionStorage.saveTurnChanges(project, sessionId, next)
            current
        }
        notifyTurnChangesStorageChanged()
        return backup
    }

    private fun markTurnChangesUndone(ordinal: Int, undone: Boolean) {
        synchronized(turnChangeLock) {
            val current = SessionStorage.loadTurnChanges(project, sessionId)
            val snapshot = current[ordinal] ?: return
            if (snapshot.undone == undone) return
            SessionStorage.saveTurnChanges(project, sessionId, current + (ordinal to snapshot.copy(undone = undone)))
        }
        notifyTurnChangesStorageChanged()
    }

    /**
     * A panel keeps its own copy of the per-turn snapshots and writes the whole
     * map on the next turn. An edit truncates or restores the file behind it, so
     * the panel must reload before that write or deleted turns come back.
     */
    private fun notifyTurnChangesStorageChanged() {
        project.runInEdt {
            if (disposed) return@runInEdt
            turnChangesStorageListeners.forEach { listener ->
                runCatching { listener() }
                    .onFailure { log.warn("Failed to reload turn changes for $sessionId", it) }
            }
        }
    }

    /** Copies history through the selected prompt's completed turn into a normal session. */
    fun forkFromPrompt(prompt: ConversationItem.User) {
        if (prompt.internalOnly) return
        if (!isPromptTurnComplete(prompt)) {
            appendMessageActionError("session.action.error.incomplete")
            return
        }
        if (isTurnActive || serverTurn) {
            appendMessageActionError("session.action.error.busy")
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                val snapshot = visibleServerSnapshot()
                val serverPrompt = resolveServerPrompt(prompt, snapshot)
                    ?: throw IllegalStateException(MyMessageBundle.message("session.action.error.serverId"))
                val visibleUsers = visibleServerUsers(snapshot)
                val index = visibleUsers.indexOfFirst { it.id == serverPrompt.id }
                val cutoff = visibleUsers.getOrNull(index + 1)?.id
                val forked = service.forkSession(sessionId, cutoff, sideChat = false).first
                val sourceTitle = SessionStorage.customTitle(project, sessionId)
                    ?: prompt.text.lineSequence().firstOrNull { it.isNotBlank() }?.take(36)
                    ?: MyMessageBundle.message("session.action.fork.current")
                val title = MyMessageBundle.message("session.action.fork.title", sourceTitle)
                runCatching { service.renameSession(forked, title) }
                    .onFailure { log.warn("Failed to set forked session title for $forked", it) }
                SessionStorage.setCustomTitle(project, forked, title)
                project.runInEdt {
                    DevEcoSessionActions.forProject(project).ops.openSession(forked, title)
                    DevEcoSessionActions.forProject(project).refreshUi()
                }
            }.onFailure { failure ->
                log.warn("Failed to fork session $sessionId", failure)
                appendMessageActionError("session.action.error.fork", errorMessage(failure))
            }
        }
    }

    /**
     * The changes card is a file-only undo. It never touches the conversation or
     * the backend revert state: the turn's captured before text is the source of
     * truth, so added and deleted files are handled too.
     */
    fun undoTurnChanges(prompt: ConversationItem.User, changes: List<ChangeEntry>) {
        changeTurnFiles(prompt, changes, requestedUndone = false)
    }

    /** Re-applies a card's after side without touching the conversation. */
    fun redoTurnChanges(prompt: ConversationItem.User) {
        changeTurnFiles(prompt, emptyList(), requestedUndone = true)
    }

    private fun changeTurnFiles(
        prompt: ConversationItem.User,
        _clickedChanges: List<ChangeEntry>,
        requestedUndone: Boolean,
    ) {
        if (prompt.internalOnly) return
        clearTurnChangeError(prompt.id)
        if (isTurnActive || serverTurn) {
            showTurnChangeError(prompt, "session.action.error.busy")
            return
        }
        if (revertPending || editSubmitting || editUncertain) {
            showTurnChangeError(prompt, "session.action.error.turnChangesConflictNoPath")
            return
        }
        if (prompt.id in undoingTurnPromptIds) return
        if (!fileMutationInProgress.compareAndSet(false, true)) {
            showTurnChangeError(prompt, "session.action.error.turnChangesConflictNoPath")
            return
        }
        val cards = conversationThread.items().toList()
        val promptSource = conversationThread.sourceMessageId(prompt)
        val ordinal = cards.asSequence()
            .filterIsInstance<ConversationItem.User>()
            .filterNot { it.internalOnly }
            .indexOfFirst {
                it.id == prompt.id ||
                    (promptSource != null && conversationThread.sourceMessageId(it) == promptSource)
            }
        undoingTurnPromptIds = undoingTurnPromptIds + prompt.id
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                // Rebuilding walks every turn and may diff full file texts, so keep it
                // off the EDT. The snapshot of conversation cards is taken above.
                val stored = if (ordinal >= 0) loadTurnChanges()[ordinal] else null
                if (promptSource != null &&
                    fileLedger.hasCommittedTurnEdits(fileLedger.activeBranchId(), promptSource)
                ) {
                    val direction = fileLedger.isTurnUndone(fileLedger.activeBranchId(), promptSource)
                        ?: stored?.undone
                        ?: requestedUndone
                    val undo = !direction
                    val branchId = fileLedger.activeBranchId()
                    val restoreHint = fileLedger.prepareTurnRestore(branchId, promptSource, undo)
                    org.deveco.code.session.ledger.LedgerPlanLocks.acquire(
                        initial = restoreHint,
                        paths = { it.actions.map { action -> action.path } },
                    ) {
                        fileLedger.prepareTurnRestore(branchId, promptSource, undo)
                    }.use { locked ->
                        val plan = locked.value
                        if (plan.blocked.isNotEmpty()) {
                            if (plan.blocked.values.any {
                                    it is org.deveco.code.session.ledger.LedgerRestoreBlock.LaterTurnConflict
                                }
                            ) {
                                showTurnChangeError(prompt, "session.action.error.turnChangesConflictNoPath")
                            } else {
                                showTurnRestoreConflict(prompt, plan.blocked.keys)
                            }
                            finishTurnUndo(prompt.id, succeeded = false)
                            return@executeOnPooledThread
                        }
                        ensureNoUnsavedLedgerPaths(plan.actions.map { it.pathRaw })
                        fileLedger.applyTurnRestore(plan, undo, locksHeld = true) { write ->
                            runLedgerFileWrite(plan.actions.map { it.path }) { write() }
                        }
                        if (ordinal >= 0) markTurnChangesUndone(ordinal, !direction)
                        finishTurnUndo(prompt.id, succeeded = true)
                        return@executeOnPooledThread
                    }
                }
                showTurnChangeError(prompt, "session.action.error.turnChangesConflictNoPath")
                finishTurnUndo(prompt.id, succeeded = false)
            } catch (failure: TurnChangeApplyException) {
                log.warn("Failed to compensate turn changes for $sessionId", failure)
                showTurnRestoreConflict(prompt, failure.detail?.split(", ").orEmpty())
                finishTurnUndo(prompt.id, succeeded = false)
            } catch (failure: LedgerCompensationException) {
                log.warn("Failed to compensate ledger changes for $sessionId", failure)
                showTurnRestoreConflict(prompt, failure.paths)
                finishTurnUndo(prompt.id, succeeded = false)
            } catch (failure: LedgerRestoreConflict) {
                log.warn("Ledger file conflict for $sessionId: ${failure.pathRaw}")
                showTurnRestoreConflict(prompt, listOf(failure.pathRaw))
                finishTurnUndo(prompt.id, succeeded = false)
            } catch (failure: org.deveco.code.session.ledger.LedgerPathLocked) {
                log.info("Ledger path is busy for $sessionId: ${failure.pathRaw}")
                showTurnChangeError(prompt, "session.action.error.turnChangesConflictNoPath")
                finishTurnUndo(prompt.id, succeeded = false)
            } catch (failure: Throwable) {
                log.warn("Failed to change turn files for $sessionId", failure)
                showTurnChangeError(prompt, "session.action.error.turnChangesConflictNoPath")
                finishTurnUndo(prompt.id, succeeded = false)
            } finally {
                fileMutationInProgress.set(false)
            }
        }
    }

    private class TurnChangeApplyException(val key: String, val detail: String?) :
        IllegalStateException(key)

    /**
     * Clears the busy state and, on success, asks panels to reload the
     * authoritative snapshot through the single storage-change channel.
     */
    private fun finishTurnUndo(promptId: String, succeeded: Boolean) {
        project.runInEdt {
            if (disposed) return@runInEdt
            if (succeeded) turnChangeErrors.remove(promptId)
            undoingTurnPromptIds = undoingTurnPromptIds - promptId
        }
    }

    private fun showTurnChangeError(
        prompt: ConversationItem.User,
        key: String,
        detail: String? = null,
    ) {
        val text = if (detail == null) MyMessageBundle.message(key) else MyMessageBundle.message(key, detail)
        project.runInEdt {
            if (!disposed) turnChangeErrors[prompt.id] = text
        }
    }

    private fun showTurnRestoreConflict(prompt: ConversationItem.User, paths: Collection<String>) {
        val detail = compactRestorePaths(paths)
        if (detail == null) {
            showTurnChangeError(prompt, "session.action.error.turnChangesConflictNoPath")
        } else {
            showTurnChangeError(prompt, "session.action.error.turnChangesConflict", detail)
        }
    }

    private fun compactRestorePaths(paths: Collection<String>): String? {
        val unique = paths.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (unique.isEmpty()) return null
        val visible = unique.take(3)
        return if (unique.size > visible.size) visible.joinToString(", ") + "…" else visible.joinToString(", ")
    }

    private fun clearTurnChangeError(promptId: String) {
        project.runInEdt {
            if (!disposed) turnChangeErrors.remove(promptId)
        }
    }

    private fun runFileWriteAction(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            if (disposed || project.isDisposed) return
            application.runWriteAction(action)
        } else {
            // ModalityState.any() is write-unsafe on platform 261: VFS writes and
            // deletions fire PSI events that must run in a write-safe context.
            WriteAction.computeAndWait<Unit, Exception>(
                {
                    if (!disposed && !project.isDisposed) action()
                },
                ModalityState.nonModal(),
            )
        }
    }

    private fun unsavedLedgerPaths(paths: List<String>): List<String> {
        val candidates = paths.mapNotNull { raw ->
            val path = runCatching {
                val candidate = java.nio.file.Path.of(raw)
                val resolved = if (candidate.isAbsolute || project.basePath == null) {
                    candidate
                } else {
                    java.nio.file.Path.of(project.basePath).resolve(candidate)
                }
                resolved.toAbsolutePath().normalize()
            }.getOrNull() ?: return@mapNotNull null
            raw to path
        }
        if (candidates.isEmpty()) return emptyList()
        return ReadAction.compute<List<String>, RuntimeException> {
            val documents = FileDocumentManager.getInstance()
            candidates.mapNotNull { (raw, path) ->
                val document = LocalFileSystem.getInstance().findFileByIoFile(path.toFile())
                    ?.let(documents::getCachedDocument)
                    ?: return@mapNotNull null
                raw.takeIf { documents.isDocumentUnsaved(document) }
            }
        }
    }

    private fun ensureNoUnsavedLedgerPaths(paths: List<String>) {
        val unsaved = unsavedLedgerPaths(paths)
        if (unsaved.isNotEmpty()) {
            throw TurnChangeApplyException(
                "session.action.error.turnChangesUnsaved",
                unsaved.distinct().joinToString(", "),
            )
        }
    }

    private fun runLedgerFileWrite(paths: List<java.nio.file.Path>, action: () -> Unit) {
        var ran = false
        runFileWriteAction {
            action()
            ran = true
            paths.mapNotNull(::documentFor).forEach {
                FileDocumentManager.getInstance().reloadFromDisk(it)
            }
        }
        if (!ran) throw IllegalStateException("File restore was cancelled")
    }

    private fun documentFor(path: Path) = runCatching {
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(path.toFile())
            ?.let { FileDocumentManager.getInstance().getDocument(it) }
    }.getOrNull()

    private fun removeLocalPromptAndLater(prompt: ConversationItem.User) {
        val current = conversationThread.items()
        val promptSource = conversationThread.sourceMessageId(prompt)
        val index = current.indexOfFirst {
            it.id == prompt.id ||
                (promptSource != null && it is ConversationItem.User &&
                    conversationThread.sourceMessageId(it) == promptSource)
        }
        if (index >= 0) conversationThread.restore(current.take(index))
    }

    /** Drops replay decorations for [userMsgIndex] and every later prompt. */
    private fun discardPromptArtifactsFrom(userMsgIndex: Int) {
        val attachmentsByIndex = SessionStorage.loadAttachmentsByIndex(project, sessionId)
        val keptAttachments = attachmentsByIndex.filterKeys { it < userMsgIndex }
        if (keptAttachments.size != attachmentsByIndex.size) {
            SessionStorage.saveAttachments(project, sessionId, keptAttachments)
        }
        val fileRefsByIndex = SessionStorage.loadFileRefsByIndex(project, sessionId)
        val keptFileRefs = fileRefsByIndex.filterKeys { it < userMsgIndex }
        if (keptFileRefs.size != fileRefsByIndex.size) {
            SessionStorage.saveFileRefs(project, sessionId, keptFileRefs)
        }
        val originalTexts = SessionStorage.loadOriginalTexts(project, sessionId)
        val keptOriginalTexts = originalTexts.filterKeys { it < userMsgIndex }
        if (keptOriginalTexts.size != originalTexts.size) {
            SessionStorage.saveOriginalTexts(project, sessionId, keptOriginalTexts)
        }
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

    private fun clearSuggestedPrompts() {
        suggestionGeneration.incrementAndGet()
        suggestionAnchor = null
        pendingSuggestionAnchor = null
        if (suggestedPrompts.isNotEmpty()) suggestedPrompts = emptyList()
    }

    private fun requestSuggestedPrompts(expectedAnchor: String? = null) {
        if (!SuggestedPromptsSettingsStore.isEnabled()) {
            log.info("requestSuggestedPrompts skipped: disabled, sessionId=$sessionId")
            return
        }
        // status.ready is written asynchronously (invokeLater) by TurnStatusListener for the
        // same Settled event, so it is still false during this synchronous dispatch. Use the
        // session lifecycle instead: a settled turn means the backend load already succeeded.
        val loaded = chatSession.lifecycle.isLoaded
        if (disposed || detached || !loaded) {
            log.info(
                "requestSuggestedPrompts skipped: sessionId=$sessionId, " +
                    "disposed=$disposed, detached=$detached, loaded=$loaded"
            )
            return
        }
        // Gate: only request next-turn suggestions while the session is idle
        // and the latest turn provides both sides of the conversation. A
        // queued prompt is about to start the next turn, a running turn owns
        // the floor, and a server-driven turn (background re-prompt) may have
        // no real user message or reply, so generating suggestions now would
        // be thrown away or baseless. Skipping keeps the LLM call (and any
        // later persistence) out of non-idle windows.
        if (responding || queuedPrompts.isNotEmpty()) {
            log.info(
                "requestSuggestedPrompts skipped: session busy, " +
                    "sessionId=$sessionId, responding=$responding, " +
                    "serverTurn=$serverTurn, queued=${queuedPrompts.size}"
            )
            return
        }
        val anchor = conversationThread.latestReplyAnchor() ?: run {
            log.info("requestSuggestedPrompts skipped: no eligible reply, sessionId=$sessionId")
            return
        }
        if (expectedAnchor != null && anchor != expectedAnchor) return
        if (anchor == suggestionAnchor) {
            log.info("requestSuggestedPrompts reused: sessionId=$sessionId, anchor=$anchor")
            return
        }
        val ids = conversationThread.suggestionMessageIds(anchor) ?: run {
            pendingSuggestionAnchor = anchor
            log.info("requestSuggestedPrompts deferred: missing message IDs, sessionId=$sessionId")
            return
        }
        pendingSuggestionAnchor = null
        val generation = suggestionGeneration.incrementAndGet()
        suggestionAnchor = anchor
        suggestedPrompts = emptyList()
        val modelId = selectedModel?.id
        log.info(
            "requestSuggestedPrompts: requesting sessionId=$sessionId, model=${modelId ?: "<default>"}, " +
                "assistantMessages=${ids.assistantMessageIds.size}"
        )
        background.execute {
            val suggestions = try {
                fetchSuggestions(sessionId, modelId, ids.userMessageId, ids.assistantMessageIds)
            } catch (error: Exception) {
                log.warn(
                    "requestSuggestedPrompts failed: sessionId=$sessionId, " +
                        "model=${modelId ?: "<default>"}: ${error.message}",
                    error,
                )
                return@execute
            }
            project.runInEdt {
                if (
                    generation != suggestionGeneration.get() ||
                    disposed ||
                    prompting
                ) {
                    log.info(
                        "requestSuggestedPrompts dropped: sessionId=$sessionId, " +
                            "staleGeneration=${generation != suggestionGeneration.get()}, " +
                            "disposed=$disposed, prompting=$prompting"
                    )
                    return@runInEdt
                }
                // The turn moved on while the request was in flight: the capsule
                // must describe the reply the user ends up seeing.
                if (conversationThread.latestReplyAnchor() != anchor) {
                    log.info(
                        "requestSuggestedPrompts dropped: stale anchor, sessionId=$sessionId, " +
                            "anchor=$anchor"
                    )
                    return@runInEdt
                }
                log.info(
                    "requestSuggestedPrompts: sessionId=$sessionId, " +
                        "model=${modelId ?: "<default>"}, count=${suggestions.size}"
                )
                suggestedPrompts = suggestions
            }
        }
    }

    /** The session's editor was (re)opened: leave headless mode. */
    internal fun markAttached() {
        val reattached = detached
        val catchUpAttachRefresh = reattached && attachRefreshPending.getAndSet(false)
        sessionLifecycle.attach()
        completionNotifier?.clear(sessionId)
        if (editUncertain) {
            expectedEditMessageId?.let(editReconcileScheduler::wake)
        }
        // While headless we skipped SESSION_REFRESH_TOPIC refreshes and the global-model
        // preference write. Catch up only when something actually changed, not merely
        // because a side-chat tab became visible again.
        if (reattached) {
            if (catchUpAttachRefresh) {
                refreshCommands()
                sessionOptions.refreshModels()
            }
            sessionOptions.applyGlobalModelPreference()
        }
        // claimRoute takes the backend monitor; never on the EDT (editor open path).
        ApplicationManager.getApplication().executeOnPooledThread { service.claimSession(sessionId) }
        elicitationQuestions.recover()
        if (reattached) {
            pendingSuggestionAnchor?.let { anchor ->
                pendingSuggestionAnchor = null
                requestSuggestedPrompts(expectedAnchor = anchor)
            }
        }
    }

    /** The editor closed while a turn is in flight: stay headless until [onTurnFinished] fires. */
    internal fun markDetached(onTurnFinished: () -> Unit) {
        // Keep suggestedPrompts: the capsule belongs to this session's UI state and
        // must survive a switch away, so switching back re-renders it instead of
        // losing a suggestion the user had not acted on yet.
        fileLedger.releaseMemory()
        sessionLifecycle.detach(onTurnFinished)
    }

    private fun cancelPendingTodos() {
        todoDockHandler.cancelInProgress()
    }

    fun refreshCommands() {
        sessionCommands.refresh()
    }

    fun sendPrompt(text: String): Boolean {
        clearSuggestedPrompts()
        val draft = chatSession.draft
        val previousText = draft.text
        draft.text = text
        return try {
            sendPrompt(draft)
        } finally {
            draft.text = previousText
        }
    }

    fun sendPrompt(draft: PromptDraft = chatSession.draft, messageId: String? = null): Boolean =
        sendPromptInternal(
            draft,
            messageId ?: newEditMessageId(),
            allowDuringEdit = false,
        )

    private fun sendPromptInternal(
        draft: PromptDraft,
        messageId: String?,
        allowDuringEdit: Boolean,
        onRequestFinished: (() -> Unit)? = null,
    ): Boolean {
        if (fileMutationInProgress.get()) {
            if (!allowDuringEdit) {
                appendMessageActionError("session.action.error.turnChangesPending")
            }
            return false
        }
        if (promptSendBlockedByEditState(
                editSubmitting = editSubmitting,
                editUncertain = editUncertain,
                revertPending = revertPending,
                allowDuringEdit = allowDuringEdit,
            )
        ) {
            return false
        }
        if (!allowDuringEdit) {
            revertPending = false
            retainedEditRevert = null
        }
        messageId?.let { fileLedger.markMessage(fileLedger.activeBranchId(), it) }
        val pending = chatSession.pendingPromptDraft
        return if (pending != null) {
            chatSession.pendingPromptDraft = null
            promptTurn.submitPending(
                pending = pending,
                draft = draft,
                messageId = messageId,
                onRequestFinished = onRequestFinished,
            )
        } else {
            promptTurn.submit(
                draft = draft,
                messageId = messageId,
                onRequestFinished = onRequestFinished,
            )
        }
    }

    fun sendPendingPromptDraft(draft: PromptDraft = chatSession.draft): Boolean {
        if (fileMutationInProgress.get()) {
            appendMessageActionError("session.action.error.turnChangesPending")
            return false
        }
        if (pendingPromptSendBlockedByEditState(editSubmitting, editUncertain, revertPending)) return false
        val pending = chatSession.pendingPromptDraft ?: return false
        chatSession.pendingPromptDraft = null
        revertPending = false
        retainedEditRevert = null
        val messageId = newEditMessageId()
        fileLedger.markMessage(fileLedger.activeBranchId(), messageId)
        return promptTurn.submitPending(pending, draft, messageId = messageId)
    }

    fun recentSlashCommandNames(limit: Int = 12): List<String> =
        chatSession.promptHistory.prompts.asSequence()
            .mapNotNull { slashCommandName(it.text) }
            .filterNot { it.equals("models", ignoreCase = true) }
            .distinctBy { it.lowercase() }
            .take(limit)
            .toList()

    fun enqueuePrompt(
        text: String,
        parts: List<PromptPart> = chatSession.draft.parts.toList(),
    ): QueuedPrompt {
        val item = QueuedPrompt(
            id = "queue-${System.nanoTime()}-${queuedPromptSequence.incrementAndGet()}",
            text = text.trim(),
            parts = parts,
        )
        queuedPrompts.add(item)
        persistQueuedPrompts()
        return item
    }

    fun interjectPrompt(
        text: String,
        parts: List<PromptPart> = chatSession.draft.parts.toList(),
    ): Boolean {
        val promptText = text.trim()
        if (promptText.isEmpty() && parts.isEmpty()) return false
        if (!responding && !serverTurn) {
            return promptTurn.submit(
                PromptDraft().apply {
                    this.text = promptText
                    this.parts.addAll(parts)
                },
            )
        }
        val sequence = queuedPromptSequence.incrementAndGet()
        val messageId = "msg_steer_${System.nanoTime()}_$sequence"
        val prompt = PromptDraft.promptOf(promptText, parts, expandedTextSnapshot = null)
        val input = ConversationInput.fromPrompt(
            id = "USER-steer-$sequence",
            prompt = prompt,
            delivery = PromptDelivery.STEER,
        )
        enqueueSessionUiUpdate {
            if (!disposed) {
                conversationThread.appendUser(
                    input = input,
                    delivery = PromptDelivery.STEER,
                    sourceMessageId = messageId,
                )
            }
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                service.steerPrompt(
                    sessionId = sessionId,
                    prompt = prompt,
                    messageId = messageId,
                    agent = selectedMode?.id,
                    providerId = selectedModel?.providerId,
                    modelId = selectedModel?.modelId,
                    variant = selectedEffort?.id,
                )
            }.onFailure { failure ->
                log.warn("Steer request failed, sessionId=$sessionId", failure)
                enqueueSessionUiUpdate {
                    if (disposed) return@enqueueSessionUiUpdate
                    conversationThread.removeMessage(input.id)
                    if (!chatSession.draft.hasContent && chatSession.pendingPromptDraft == null) {
                        chatSession.draft.text = promptText
                        parts.forEach(chatSession.draft::addContextPart)
                        chatSession.restoreDraft = promptText.takeIf { it.isNotEmpty() }
                    } else {
                        enqueuePrompt(promptText, parts)
                    }
                    appendMessageActionError("session.error.steer", errorMessage(failure))
                }
            }
        }
        return true
    }

    fun removeQueuedPrompt(id: String) {
        if (queuedPrompts.removeAll { it.id == id }) persistQueuedPrompts()
    }

    fun moveQueuedPrompt(from: Int, to: Int) {
        if (from !in queuedPrompts.indices) return
        val target = to.coerceIn(0, queuedPrompts.lastIndex)
        if (from == target) return
        val item = queuedPrompts.removeAt(from)
        queuedPrompts.add(target, item)
        persistQueuedPrompts()
    }

    fun editQueuedPrompt(id: String) {
        val index = queuedPrompts.indexOfFirst { it.id == id }
        if (index < 0) return
        queuedPromptToEdit = queuedPrompts.removeAt(index)
        persistQueuedPrompts()
    }

    fun sendQueuedPromptNow(id: String) {
        val index = queuedPrompts.indexOfFirst { it.id == id }
        if (index < 0) return
        if (responding || serverTurn) {
            if (index > 0) {
                val item = queuedPrompts.removeAt(index)
                queuedPrompts.add(0, item)
                persistQueuedPrompts()
                return
            }
            val item = queuedPrompts.removeAt(0)
            persistQueuedPrompts()
            if (!interjectPrompt(item.text, item.parts)) {
                queuedPrompts.add(0, item)
                persistQueuedPrompts()
            }
            return
        }
        if (index > 0) {
            val item = queuedPrompts.removeAt(index)
            queuedPrompts.add(0, item)
            persistQueuedPrompts()
        }
        dispatchNextQueuedPrompt()
    }

    private fun persistQueuedPrompts() {
        project.getService(SessionViewStateStore::class.java)?.update(sessionId) { existing ->
            (existing ?: SessionViewState.initial()).copy(queuedPrompts = queuedPrompts.toList())
        }
    }

    private fun persistSessionConfiguration(effortId: String? = null, permissionModeId: String? = null) {
        project.getService(SessionViewStateStore::class.java)?.update(sessionId) { existing ->
            val current = existing ?: SessionViewState.initial()
            current.copy(
                selectedEffortId = effortId ?: current.selectedEffortId,
                permissionModeId = permissionModeId ?: current.permissionModeId,
            )
        }
    }

    private fun dispatchNextQueuedPrompt() {
        if (disposed || dispatchingQueuedPrompt ||
            !ready || responding || serverTurn || memoryLimitReached
        ) {
            return
        }
        val item = queuedPrompts.firstOrNull() ?: return
        val draft = PromptDraft().apply {
            text = item.text
            parts.addAll(item.parts)
        }
        dispatchingQueuedPrompt = true
        try {
            if (promptTurn.submit(draft)) {
                queuedPrompts.removeAt(0)
                persistQueuedPrompts()
            }
        } finally {
            dispatchingQueuedPrompt = false
        }
    }

    fun clearConversation() {
        clearSuggestedPrompts()
        enqueueSessionUiUpdate {
            conversationReset.clear()
            unownedTerminalErrors.clear()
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

    fun openFileAtLine(path: String, line: Int, endLine: Int? = null, column: Int = 0) =
        sessionContext.openFileAtLine(path, line, endLine, column)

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

    fun selectEffort(id: String) {
        sessionOptions.selectEffort(id)
    }

    fun selectPermissionMode(mode: PermissionMode) {
        if (permissionMode == mode) return
        permissionMode = mode
        persistSessionConfiguration(permissionModeId = mode.id)
    }

    fun selectPermissionModeById(id: String) {
        PermissionMode.entries.firstOrNull { it.id == id }?.let(::selectPermissionMode)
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
        // A controller can reach dispose twice: its panel owner releases it and
        // the main-chat registry adopts then evicts the same instance. Keep the
        // teardown single-shot so listeners and pending requests are not torn
        // down twice (cancelPending would answer a settled request again).
        if (disposed) return
        disposed = true
        if (!project.isDisposed) {
            val store = SubagentStore.getInstance(project)
            store.releaseOwner(initialSessionId)
            store.releaseOwner(sessionId)
        }
        sessionLifecycle.dispose()
        unownedTerminalErrors.clear()
        messageBusConnection.disconnect()
        service.removeSessionListener(listener)
        service.removePermissionHandler(permissionHandler)
        service.removeElicitationHandler(elicitationHandler)
        service.removeBackgroundSettledHandler(backgroundSettledHandler)
        service.removeOnRunningChanged(runningListener)
        turnChangesStorageListeners.clear()
        retainedEditFileOperation.release()
        editReconcileScheduler.stop()
        editTracker.clear()
        fileLedger.releaseMemory()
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
        clearSuggestedPrompts()
        if (inheritedMessages == null) {
            val boundary = service.sideChatInheritedMessages(sessionId)
            if (boundary != null) {
                sideChat = true
                inheritedMessages = boundary
                onInheritedMessagesKnown?.invoke(boundary)
            }
        }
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
        onSettled = { dispatchNextQueuedPrompt() },
        log = log,
    ).also { sessionContext.promptRecovery = it }
    private val turnStatusListener = TurnStatusListener(sessionContext, turnEventConnection) {
        dispatchNextQueuedPrompt()
    }
    private val turnPromptListener = TurnPromptListener(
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
                    pendingSuggestionAnchor = null
                    conversationStream.resetActiveStreamIds()
                }

                is TurnEvent.Settled -> {
                    if (event.refined) return
                    val settledTurnId = bindSettledTurnChanges(event)
                    val ledgerTurnId = settledTurnId ?: event.userMessageId?.takeIf { it.isNotBlank() }
                    ApplicationManager.getApplication().executeOnPooledThread {
                        if (!disposed) {
                            if (ledgerTurnId != null) {
                                fileLedger.settleTurn(fileLedger.activeBranchId(), ledgerTurnId)
                            } else {
                                fileLedger.reconcilePendingCaptures(null)
                            }
                        }
                    }
                    if (event.dispatched && event.submittedFromComposer && event.userMessageId == null) {
                        chatSession.markSnapshotDirty()
                    }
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
                        if (!detached) {
                            requestSuggestedPrompts()
                        } else if (SuggestedPromptsSettingsStore.isEnabled()) {
                            pendingSuggestionAnchor = conversationThread.latestReplyAnchor()
                        }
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
        appendError = { message ->
            conversationThread.appendSystemMessage(
                MyMessageBundle.message("session.message.system"),
                message,
                idPrefix = PROVISIONAL_ERROR_ID_PREFIX,
            )
        },
        appendCreditError = { activityId, message ->
            conversationThread.showCreditExhaustedForTurn(
                activityId = activityId,
                errorText = message ?: MyMessageBundle.message("session.error.creditExhausted"),
                cloudMessage = message,
            )
        },
    )
    private val unownedTerminalErrors = UnownedTerminalErrorHandler(
        sessionId = { sessionId },
        activityIdForMessage = { messageId ->
            conversationThread.activities.firstOrNull { activity ->
                activity.items.any { item ->
                    item is ConversationItem.Assistant.Text &&
                        (item.id == messageId || conversationThread.sourceMessageId(item) == messageId)
                }
            }?.id
        },
        applyCanonicalTurnResult = { activityId, messageId, error ->
            conversationThread.applyCanonicalTurnResult(
                activityId = activityId,
                result = ActivityResult.Failed(error),
                completedAt = null,
                serverMessageId = messageId,
            )
        },
        refreshSnapshot = conversationLoader::refreshSnapshot,
        addSystemMessage = { message ->
            addSystemMessage(MyMessageBundle.message("session.message.system"), message)
        },
        appendOrphanFailedAssistant = { messageId, errorText ->
            // handle() already drains on the session update queue: appending in
            // the same task keeps the placeholder inside the failed turn. A
            // second enqueue would land after later replay notifications and
            // mark the NEXT turn failed via ConversationActivity.refreshState.
            if (!disposed) conversationThread.appendOrphanTerminalError(messageId, errorText)
        },
        log = log,
    )
    private val canonicalResultHandler = CanonicalResultHandler(
        context = sessionContext,
        connection = turnEventConnection,
        onCanonicalUnavailable = { activityId, userMessageId ->
            unownedTerminalErrors.showCanonicalUnavailable(activityId, userMessageId)
        },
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
        onTerminalTurnError = { terminal -> promptTurn.failActiveTurn(terminal.error) },
        onUnownedTerminalError = unownedTerminalErrors::handle,
        onUserMessage = conversationLoader::handleUserMessage,
        onThought = conversationStream::onThought,
        onToolCall = toolCallProjection::apply,
        onEditAdmission = ::handleEditAdmission,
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
        val subagentTool = tool is ConversationItem.Assistant.ToolItem.Subagent ||
            previousTool is ConversationItem.Assistant.ToolItem.Subagent
        val childSessionId = if (subagentTool) {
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
            conversationThread.subagentChildren[item.id] = it
            // The child link appearing is when the subagent starts running; the
            // row timer ages from this moment instead of the dispatch receipt.
            if (item.status() == ToolCallStatus.IN_PROGRESS) {
                conversationThread.subagentStartedAtById.putIfAbsent(item.id, System.currentTimeMillis())
            }
            val model = subagentModelMetaOf(tool?.rawOutput())
                ?: previousTool?.rawOutput()?.let(::subagentModelMetaOf)
            if (model != null) conversationThread.subagentModels[item.id] = model
        }
        if (previous == null) {
            // Replay can project a restored tool with no in-memory predecessor.
            // Keep the restored user choice instead of resetting it to the default.
            expandedTools.putIfAbsent(item.id, item.status() == ToolCallStatus.FAILED)
        } else if (item.status() == ToolCallStatus.FAILED &&
            previous.status() != ToolCallStatus.FAILED
        ) {
            expandedTools[item.id] = true
        }
        if (!sessionLoading &&
            item.status() == ToolCallStatus.COMPLETED &&
            previous?.status() != ToolCallStatus.COMPLETED &&
            tool is ConversationItem.Assistant.ToolItem.Shell
        ) {
            SaveAndSyncHandler.getInstance().scheduleRefresh()
        }
    }

    private fun capturePermissionToolCall(request: RequestPermissionRequest) {
        val tool = toolItemFrom(request.toolCall) as?
            ConversationItem.Assistant.ToolItem.FileMutation ?: return
        val activityId = conversationThread.interactionActivityId()
        val turnId = turnIdForToolItem(tool.id) ?: turnIdForActivity(activityId)
        if (ChangeCardLog.enabled()) {
            log.info(
                "[change-card] permission session=$sessionId call=${tool.callId()} " +
                    "activity=$activityId turn=$turnId source=${tool.name()}",
            )
        }
        project.messageBus.publishToolBusEvent(
            ToolBusEvent.PermissionRequested(
                sessionId = sessionId,
                activityId = activityId,
                turnId = turnId,
                toolCallId = tool.callId(),
                toolCall = request.toolCall,
            ),
        )
    }

    private fun turnIdForActivity(activityId: String?): String? {
        val activity = activityId?.let(conversationThread::activity) ?: return null
        val prompt = activity.items.firstOrNull {
            it is ConversationItem.User && !it.internalOnly
        } ?: return null
        return conversationThread.sourceMessageId(prompt)?.takeIf { it.isNotBlank() }
    }

    private fun bindSettledTurnChanges(event: TurnEvent.Settled): String? {
        val turnId = event.userMessageId?.takeIf { it.isNotBlank() }
            ?: turnIdForActivity(event.activityId)
            ?: return null
        val calls = conversationThread.activity(event.activityId)?.items
            .orEmpty()
            .mapNotNull { item ->
                when (item) {
                    is ConversationItem.Assistant.ToolItem.FileMutation -> item.callId() to null
                    is ConversationItem.Assistant.ToolItem.Shell ->
                        item.callId() to FileChangeLedger.SHELL_CAPTURE_ADAPTER
                    else -> null
                }
            }
            .distinctBy { it.first }
        if (calls.isEmpty()) return turnId
        calls.forEach { (callId, captureAdapter) ->
            fileLedger.bindTurn(callId, turnId, captureAdapter)
        }
        if (ChangeCardLog.enabled()) {
            log.info(
                "[change-card] session=$sessionId turn-settled-bind " +
                    "activity=${event.activityId} turn=$turnId calls=${calls.size}",
            )
        }
        return turnId
    }

    // One answer is split into several AGENT items whenever a tool call separates the
    // streamed text (each text block carries its own messageId). Copy needs the turn's
    // answer re-joined across those segments without crossing the next logical turn.
    fun turnAgentText(item: ConversationItem): String = collectTurnAgentText(conversationThread.items(), item)

    private fun visibleServerSnapshot(): List<DevEcoHttpApi.SessionMessageTime> =
        service.sessionMessages(sessionId)
            .drop(inheritedMessages ?: 0)
            .sortedWith(compareBy({ it.createdAt }, { it.id }))

    private fun visibleServerUsers(
        snapshot: List<DevEcoHttpApi.SessionMessageTime>,
    ): List<DevEcoHttpApi.SessionMessageTime> =
        snapshot.filter { it.role == "user" && !it.replayInvisibleUser() && it.hasVisibleUserParts() }

    private fun resolveServerPrompt(
        prompt: ConversationItem.User,
        snapshot: List<DevEcoHttpApi.SessionMessageTime>,
    ): DevEcoHttpApi.SessionMessageTime? {
        val users = visibleServerUsers(snapshot)
        conversationThread.sourceMessageId(prompt)?.let { source ->
            users.firstOrNull { it.id == source }?.let { return it }
        }
        val localUsers = conversationThread.items()
            .filterIsInstance<ConversationItem.User>()
            .filterNot { it.internalOnly }
        return users.getOrNull(localUsers.indexOfFirst { it.id == prompt.id })
    }

    private fun resolveServerAssistantId(
        agent: ConversationItem.Assistant.Text,
        snapshot: List<DevEcoHttpApi.SessionMessageTime>,
    ): String? {
        val assistants = snapshot.filter { it.role == "assistant" }
        conversationThread.sourceMessageId(agent)?.let { source ->
            assistants.firstOrNull { it.id == source }?.let { return it.id }
        }
        val prompt = promptBefore(agent) ?: return null
        val serverPrompt = resolveServerPrompt(prompt, snapshot) ?: return null
        val candidates = assistants.filter { it.parentID == serverPrompt.id }
        if (candidates.isEmpty()) return null
        val items = conversationThread.items()
        val promptIndex = items.indexOfFirst { it.id == prompt.id }
        val agentIndex = items.indexOfFirst { it.id == agent.id }
        if (promptIndex < 0 || agentIndex <= promptIndex) return candidates.lastOrNull()?.id
        val localAgents = items.subList(promptIndex + 1, agentIndex + 1)
            .filterIsInstance<ConversationItem.Assistant.Text>()
        return candidates.getOrNull(localAgents.indexOfFirst { it.id == agent.id }.coerceAtLeast(0))?.id
            ?: candidates.lastOrNull()?.id
    }

    private fun promptBefore(item: ConversationItem): ConversationItem.User? {
        val items = conversationThread.items()
        val index = items.indexOfFirst { it.id == item.id }
        if (index < 0) return null
        for (cursor in index downTo 0) {
            val candidate = items[cursor]
            if (candidate is ConversationItem.User && !candidate.internalOnly) return candidate
            if (cursor < index && isTurnBoundary(candidate)) return null
        }
        return null
    }

    private fun isPromptTurnComplete(prompt: ConversationItem.User): Boolean {
        val items = conversationThread.items()
        val start = items.indexOfFirst { it.id == prompt.id }
        if (start < 0) return false
        val agents = mutableListOf<ConversationItem.Assistant.Text>()
        for (index in (start + 1) until items.size) {
            val item = items[index]
            if (isTurnBoundary(item)) break
            if (item is ConversationItem.Assistant.Text) agents += item
        }
        return agents.isNotEmpty() && agents.all { it.isComplete }
    }

    private fun appendMessageActionError(key: String, detail: String? = null) {
        val text = if (detail == null) MyMessageBundle.message(key) else MyMessageBundle.message(key, detail)
        val title = if (isFileRollbackMessage(key)) {
            ""
        } else {
            MyMessageBundle.message("session.message.system")
        }
        project.runInEdt {
            if (!disposed) {
                conversationThread.appendSystemMessage(title, text)
            }
        }
    }

    /**
     * File rollback notices are complete sentences and do not need the generic
     * "System" heading. Other action errors keep their existing heading.
     */
    private fun isFileRollbackMessage(key: String): Boolean =
        key.startsWith("session.action.error.turnChanges")

    private fun addSystemMessage(title: String, text: String) = enqueueSessionUiUpdate {
        conversationThread.appendSystemMessage(title, text)
    }

    /** Applies the UI-derived parts of a planned snapshot; runs on the EDT. */
    private fun applySnapshotUi(plan: SnapshotPlan) {
        if (!detached && !serverTurn) {
            pendingSuggestionAnchor?.let { anchor ->
                enqueueSessionUiUpdate {
                    if (pendingSuggestionAnchor == anchor && !detached && !serverTurn) {
                        pendingSuggestionAnchor = null
                        requestSuggestedPrompts(expectedAnchor = anchor)
                    }
                }
            }
        }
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

    private val missingSubagentModelLogged = mutableSetOf<String>()

    /**
     * Error/abort part states drop their metadata, so replayed cancelled THINK
     * cards lose the child-session link. Match surviving child rows back by
     * title and dispatch order, and recover each child's model for the card row.
     */
    private fun reconcileMissingChildSessions() {
        val items = conversationThread.items()
        if (items.none {
                it.toolCall() is ConversationItem.Assistant.ToolItem.Subagent &&
                    conversationThread.childSessionIdOf(it) == null
            }
        ) return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || detached || project.isDisposed) return@executeOnPooledThread
            val children = runCatching { service.sessionChildren(sessionId) }
                .onFailure { log.debug("sessionChildren failed for $sessionId", it) }
                .getOrDefault(emptyList())
            if (children.isEmpty()) return@executeOnPooledThread
            enqueueSessionUiUpdate {
                val current = conversationThread.items()
                val missing = current.filter {
                    it.toolCall() is ConversationItem.Assistant.ToolItem.Subagent &&
                        conversationThread.childSessionIdOf(it) == null
                }
                if (missing.isEmpty()) return@enqueueSessionUiUpdate
                val claimed = current.mapNotNullTo(mutableSetOf()) { conversationThread.childSessionIdOf(it) }
                val pools = reconcilePools(children, claimed)
                for ((title, cards) in missing.groupBy(::subagentCardTitle)) {
                    val pool = pools[normalizeChildTitle(title)] ?: continue
                    for (card in cards) {
                        val child = pool.removeFirstOrNull() ?: continue
                        conversationThread.subagentChildren[card.id] = child.id
                        child.modelId?.takeIf { it.isNotBlank() }?.let { modelId ->
                            conversationThread.subagentModels[card.id] = child.providerId.orEmpty() to modelId
                        }
                    }
                }
            }
        }
    }

    /**
     * Display string for a card's model row: task metadata first, then the
     * reconciled child row, then the session's concrete selection.
     */
    fun subagentModelDisplay(item: ConversationItem): String? {
        val pair = subagentModelMetaOf(item.toolCall()?.rawOutput())
            ?: conversationThread.subagentModels[item.id]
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

    private fun error(key: String, e: Exception) =
        MyMessageBundle.message(key, errorMessage(e))

    fun dismissElicitation() {
        elicitationQuestions.dismiss()
    }

    fun openAiBenefits() {
        BrowserUtil.browse(resolveAiBenefitsUrl(System.getProperty("deveco.ai.benefits.url")))
    }

}
