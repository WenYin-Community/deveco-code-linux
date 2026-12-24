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
import org.deveco.code.acp.HttpConflictException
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
import org.deveco.code.session.model.conversation.collectTurnAgentText
import org.deveco.code.session.model.conversation.isTodoTool
import org.deveco.code.session.model.conversation.isTurnBoundary
import org.deveco.code.session.model.conversation.latestReplyAnchor
import org.deveco.code.session.model.conversation.suggestionMessageIds
import org.deveco.code.session.model.conversation.locations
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
import org.deveco.code.session.panel.ChangeFileSide
import org.deveco.code.session.panel.resolvedBeforeExists
import org.deveco.code.session.panel.TurnChangeTarget
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.panel.TurnChangeUndoResolution
import org.deveco.code.session.panel.TurnChangeWrite
import org.deveco.code.session.panel.TurnChangeWritePlan
import org.deveco.code.session.panel.afterSide
import org.deveco.code.session.panel.beforeSide
import org.deveco.code.session.panel.hasIdenticalSides
import org.deveco.code.session.panel.hasReversibleSides
import org.deveco.code.session.panel.leaveSide
import org.deveco.code.session.panel.panelPath
import org.deveco.code.session.panel.planTurnChangeWrites
import org.deveco.code.session.panel.readTurnChangeFile
import org.deveco.code.session.panel.reconstructTurnChangeSnapshots
import org.deveco.code.session.panel.resolveTurnChangePath
import org.deveco.code.session.panel.resolveTurnChangesForUndo
import org.deveco.code.session.panel.targetSide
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
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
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

private data class EditRejectionResult(
    val failedFiles: List<String>,
    val unrevertFailure: Throwable?,
    val fileConflicts: List<String> = emptyList(),
    val keptRevert: Boolean = false,
    val filesKept: Boolean = false,
    /** No edit owned the pending revert, so none was written. */
    val ownerMissing: Boolean = false,
)

/**
 * A pending backend revert retained after a local send failure. Only the edit
 * that produced this revert may continue it; ordinary prompts must not consume
 * it implicitly because that would truncate the old conversation branch.
 */
private data class RetainedEditRevert(
    val sourceServerId: String,
    val fileGuards: List<EditFileGuard>,
    val restorePlan: EditRestorePlan,
)

/**
 * The real file side observed after the backend revert and before sending.
 * A null path or side means the file cannot be compared safely; restoring it
 * could overwrite a user edit, so the operation must stop instead.
 */
internal data class EditFileGuard(
    val path: Path?,
    val displayPath: String,
    val expected: ChangeFileSide?,
)

/**
 * Compares the post-revert file side with the real files before any
 * compensation. A guard that cannot be read is a conflict: without a trusted
 * leave side, writing the old text or running `unrevert` could overwrite a
 * manual edit.
 */
internal fun conflictingEditFiles(
    guards: List<EditFileGuard>,
    read: (Path) -> ChangeFileSide?,
): List<String> = guards.filter { guard ->
    val path = guard.path
    path == null || guard.expected == null || read(path) != guard.expected
}.map { it.displayPath }

private enum class EditRestorePlan {
    BACKEND_SNAPSHOT,
    TEXT,
    TEXT_KEEP_REVERT,
    KEEP_REVERT,
    CONVERSATION_ONLY,
}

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

private class EditPromptException(val key: String, val detail: String? = null) : IllegalStateException(key)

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

    /** The edit owns a retained backend revert whose state is still unresolved. */
    val editReconcilePending: Boolean
        get() = revertPending &&
            !editSubmitting &&
            retainedEditRevert?.sourceServerId == editingPrompt?.sourceServerId

    /** Giving the edit up while keeping the files is only valid for an unresolved revert. */
    val canKeepFilesAndAbandonEdit: Boolean
        get() = editReconcilePending &&
            (
                retainedEditRevert?.restorePlan == EditRestorePlan.KEEP_REVERT ||
                    retainedEditRevert?.restorePlan == EditRestorePlan.TEXT_KEEP_REVERT
                )

    @Volatile
    private var expectedEditMessageId: String? = null
    @Volatile
    private var editAdmission: CompletableFuture<String>? = null
    @Volatile
    private var retainedEditRevert: RetainedEditRevert? = null
    @Volatile
    private var editRequestFinishedFor: String? = null
    private val uncertainEditSettlements = ConcurrentHashMap.newKeySet<String>()

    /** Turns whose files are being written back by the changes card. */
    var undoingTurnPromptIds by mutableStateOf<Set<String>>(emptySet())
        private set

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

    fun canEditPrompt(prompt: ConversationItem.User): Boolean = editPromptBlockedReason(prompt) == null

    /** Returns the reason editing is unavailable, as a message key. */
    fun editPromptBlockedReason(prompt: ConversationItem.User): String? {
        if (prompt.internalOnly) return "message.tooltip.edit.disabled"
        if (prompt.text.isBlank() && prompt.attachments.isEmpty() && prompt.fileReferences.isEmpty()) {
            return "message.tooltip.edit.disabled"
        }
        if (!ready || sessionLoading) return "session.status.loading"
        if (memoryLimitReached || disposed) return "message.tooltip.edit.disabled"
        if (editSubmitting || isTurnActive || serverTurn) return "session.action.error.busy"
        if (isSideChat) return "message.tooltip.edit.disabled"
        if (chatSession.pendingPromptDraft != null) return "session.action.error.edit.pending"
        if (revertPending) return "session.action.error.edit.revert"
        if (editUncertain) return "session.action.error.edit.uncertain"
        if (editingPrompt?.sourceLocalId?.let { it != prompt.id } == true) return "message.tooltip.edit.disabled"
        if (conversationThread.sourceMessageId(prompt).isNullOrBlank()) return "message.tooltip.edit.syncing"
        return null
    }

    fun canSubmitEditPrompt(): Boolean {
        return editSubmitBlockedReason() == null
    }

    /** Returns the reason the edited prompt cannot be sent yet, as a message key. */
    fun editSubmitBlockedReason(): String? {
        val edit = editingPrompt ?: return "session.action.error.edit.source"
        if (editSubmitting) return "session.action.error.busy"
        if (!ready || sessionLoading) return "session.status.loading"
        if (memoryLimitReached || disposed) return "message.tooltip.edit.disabled"
        if (isTurnActive || serverTurn) return "session.action.error.busy"
        if (isSideChat) return "message.tooltip.edit.disabled"
        if (chatSession.pendingPromptDraft != null) return "session.action.error.edit.pending"
        if (revertPending && edit.sourceServerId != retainedEditRevert?.sourceServerId) {
            return "session.action.error.edit.revert"
        }
        if (editUncertain) return "session.action.error.edit.uncertain"
        if (!edit.draft.hasContent) return "session.action.error.edit.empty"
        return null
    }

    fun beginEditPrompt(prompt: ConversationItem.User) {
        if (!canEditPrompt(prompt)) return
        val sourceServerId = conversationThread.sourceMessageId(prompt)?.takeUnless { it.isBlank() } ?: return
        editingPrompt = EditingPrompt(
            sourceLocalId = prompt.id,
            sourceServerId = sourceServerId,
            draft = PromptDraft().apply { restore(prompt.input.prompt) },
        )
        editUncertain = false
    }

    fun cancelEditPrompt() {
        if (editingPrompt == null || editSubmitting) return
        if (editUncertain) {
            appendMessageActionError("session.action.error.edit.uncertain")
            return
        }
        val retained = retainedEditRevert
        if (revertPending) {
            if (retained == null || !canSafelyReleaseRetainedRevert(retained.restorePlan)) {
                appendMessageActionError("session.action.error.edit.revert")
                return
            }
            editSubmitting = true
            ApplicationManager.getApplication().executeOnPooledThread {
                val conflicts = conflictingEditFileGuards(retained.fileGuards)
                if (conflicts.isNotEmpty()) {
                    project.runInEdt {
                        if (disposed) return@runInEdt
                        editSubmitting = false
                        appendMessageActionError(
                            "session.action.error.turnChangesConflict",
                            conflicts.joinToString(", "),
                        )
                    }
                    return@executeOnPooledThread
                }
                val failure = runCatching { service.unrevertSession(sessionId) }.exceptionOrNull()
                project.runInEdt {
                    if (disposed) return@runInEdt
                    editSubmitting = false
                    if (failure != null) {
                        appendEditRollbackError(failure)
                    } else {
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

    /**
     * Re-runs the admission and revert queries for an edit whose result is
     * still unknown. Only one query runs at a time; the state converges through
     * the same settlement as a request-finished callback.
     */
    fun retryEditReconcile(): Boolean {
        val retained = retainedEditRevert ?: return false
        if (editSubmitting || !revertPending) return false
        // A rejected local send has no pending message id, so only the backend
        // revert state can converge; an unknown admission never invents one.
        val messageId = expectedEditMessageId
        editSubmitting = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val accepted = messageId?.let(::queryPromptAccepted)
            val hasRevert = if (accepted == true) null else service.sessionHasRevert(sessionId)
            project.runInEdt {
                if (disposed) return@runInEdt
                if (expectedEditMessageId != messageId) return@runInEdt
                editSubmitting = false
                applyEditRequestFinishedSettlement(
                    messageId = messageId,
                    accepted = accepted,
                    hasRevert = hasRevert,
                    onlyWhenUncertain = false,
                )
            }
        }
        return true
    }

    /**
     * Gives the edit up and keeps every file as it is now.
     *
     * The backend revert may already have rewritten files, and this action does
     * not restore them: it rebuilds the pending revert as a message-only
     * boundary, clears that boundary, and only then unlocks the session. Any
     * failure keeps the owner so the action can be retried.
     */
    fun keepFilesAndAbandonEdit(): Boolean {
        val retained = retainedEditRevert ?: return false
        if (editSubmitting) return false
        if (!revertPending) return false
        if (retained.restorePlan != EditRestorePlan.KEEP_REVERT &&
            retained.restorePlan != EditRestorePlan.TEXT_KEEP_REVERT
        ) {
            return false
        }
        editSubmitting = true
        ApplicationManager.getApplication().executeOnPooledThread {
            // The backend boundary must become message-only before it is
            // cleared: `unrevert` restores whatever the revert changed, so it
            // may only run once the boundary can no longer touch files.
            val boundary = runCatching {
                forceConversationOnlyRevert(sessionId, retained.sourceServerId)
            }.exceptionOrNull()
            val unrevert = if (boundary == null) {
                runCatching { service.unrevertSession(sessionId) }.exceptionOrNull()
            } else {
                null
            }
            project.runInEdt {
                if (disposed) return@runInEdt
                // A different edit may have taken over while the backend
                // calls ran; that edit owns every local field from here on.
                if (retainedEditRevert?.sourceServerId != retained.sourceServerId ||
                    editingPrompt?.sourceServerId != retained.sourceServerId
                ) {
                    return@runInEdt
                }
                editSubmitting = false
                val failure = boundary ?: unrevert
                if (failure != null) {
                    // The owner and its plan stay untouched: the action is
                    // retryable, and a retry re-creates the message-only
                    // boundary before clearing it again.
                    log.warn("Failed to abandon edit while keeping files for $sessionId", failure)
                    appendMessageActionError("session.action.error.edit.abandonFailed", errorMessage(failure))
                    DevEcoSessionActions.forProject(project).refreshUi()
                    return@runInEdt
                }
                editingPrompt = null
                revertPending = false
                editUncertain = false
                retainedEditRevert = null
                expectedEditMessageId = null
                editAdmission = null
                editRequestFinishedFor = null
                conversationLoader.invalidateSnapshots()
                conversationLoader.refreshSnapshot("edit-abandoned-files-kept")
                appendMessageActionError("session.action.warning.edit.filesKeptAbandoned")
                DevEcoSessionActions.forProject(project).refreshUi()
            }
        }
        return true
    }

    /**
     * Rolls the worktree back through the backend snapshot, truncates the
     * conversation at the edited prompt and sends inside the same session.
     *
     * `SessionRevert.revert()` already collects the patch parts after the
     * edited message and restores their files, including added and deleted
     * files. The panel only truncates its own replay metadata and lets the
     * next prompt run the backend cleanup; it must not write the worktree a
     * second time.
     */
    fun submitEditedPrompt(): Boolean {
        val edit = editingPrompt ?: return false
        // A silent return leaves the composer looking ready while the send was
        // refused, so the current blocker is always surfaced.
        editSubmitBlockedReason()?.let { reason ->
            appendMessageActionError(
                "session.action.error.edit.blocked",
                MyMessageBundle.message(reason),
            )
            return false
        }
        if (isEditDisabledSlashCommand(edit.draft.text)) {
            appendMessageActionError("session.action.error.edit.commandDisabled")
            return false
        }
        edit.draft.unsupportedAttachmentAdvice()?.let { advice ->
            appendMessageActionNotice(advice)
            return false
        }
        if (chatSession.pendingPromptDraft != null) {
            appendMessageActionError("session.action.error.edit.pending")
            return false
        }
        val retained = retainedEditRevert
        val reuseRetainedRevert = revertPending &&
            retained != null &&
            retained.sourceServerId == edit.sourceServerId
        if (revertPending && !reuseRetainedRevert) {
            appendMessageActionError("session.action.error.edit.revert")
            return false
        }
        if (reuseRetainedRevert) {
            val conflicts = conflictingEditFileGuards(retained.fileGuards)
            if (conflicts.isNotEmpty()) {
                appendMessageActionError(
                    "session.action.error.turnChangesConflict",
                    conflicts.joinToString(", "),
                )
                return false
            }
        }
        if (!edit.draft.hasContent) return false
        val source = conversationThread.items().firstOrNull { it.id == edit.sourceLocalId } as? ConversationItem.User
            ?: run {
                appendMessageActionError("session.action.error.edit.source")
                return false
            }
        val localBefore = conversationThread.items().toList()
        val ordinal = localBefore.asSequence()
            .filterIsInstance<ConversationItem.User>()
            .filterNot { it.internalOnly }
            .indexOfFirst { item ->
                item.id == source.id ||
                    conversationThread.sourceMessageId(item) == edit.sourceServerId
            }
        if (ordinal < 0) {
            appendMessageActionError("session.action.error.edit.source")
            return false
        }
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
            var textRollback: List<TurnChangeWrite> = emptyList()
            var fileGuards: List<EditFileGuard> = if (reuseRetainedRevert) {
                retained.fileGuards
            } else {
                emptyList()
            }
            var restorePlan = if (reuseRetainedRevert) {
                retained.restorePlan
            } else {
                EditRestorePlan.TEXT
            }
            var revertApplied = false
            var preexistingBackendRevert = false
            var filesKept = reuseRetainedRevert &&
                retained.restorePlan == EditRestorePlan.CONVERSATION_ONLY
            try {
                if (reuseRetainedRevert) {
                    val conflicts = conflictingEditFileGuards(fileGuards)
                    if (conflicts.isNotEmpty()) {
                        throw EditPromptException(
                            "session.action.error.turnChangesConflict",
                            conflicts.joinToString(", "),
                        )
                    }
                } else {
                    if (service.sessionHasRevert(sessionId) == true) {
                        preexistingBackendRevert = true
                        throw EditPromptException("session.action.error.edit.revert")
                    }
                    val revert = try {
                        service.revertMessage(sessionId, edit.sourceServerId, checkConflicts = true)
                    } catch (conflict: HttpConflictException) {
                        // The user owns the current file content. Keep it
                        // untouched, but still allow the conversation edit to
                        // proceed by reverting only the message boundary.
                        filesKept = true
                        try {
                            forceConversationOnlyRevert(
                                sessionId = sessionId,
                                messageId = edit.sourceServerId,
                                failureDetail = conflict.message,
                            )
                        } catch (fallback: Throwable) {
                            filesKept = false
                            log.warn(
                                "Failed to fall back to conversation-only revert for $sessionId",
                                fallback,
                            )
                            throw fallback
                        }
                    }
                    if (!revert.applied) {
                        throw EditPromptException("session.action.error.edit.revertMissing")
                    }
                    revertApplied = true
                    project.runInEdt {
                        if (disposed) return@runInEdt
                        revertPending = true
                    }
                    // A snapshot proves only that the backend captured the worktree;
                    // files are restored through patch parts. When the target range
                    // has no patch files, the recorded text chain remains the only
                    // way to undo those edits.
                    val backendSnapshotRestore = !filesKept &&
                        revert.snapshot != null &&
                        revert.filesKnown &&
                        revert.files.isNotEmpty()
                    if (!backendSnapshotRestore && !filesKept) {
                        try {
                            textRollback = applyEditTextRollback(ordinal, localBefore)
                        } catch (conflict: EditPromptException) {
                            if (conflict.key != "session.action.error.turnChangesConflict") throw conflict
                            // The no-snapshot/text path has the same user-content
                            // boundary as the backend precheck: do not write any
                            // file, but still allow the conversation edit.
                            forceConversationOnlyRevert(sessionId, edit.sourceServerId)
                            filesKept = true
                        }
                    }
                    // With a known empty file range, `unrevert` cannot write files;
                    // without `files` a legacy backend may restore the whole tree,
                    // so that path must never run after the text compensation.
                    restorePlan = when {
                        filesKept -> EditRestorePlan.CONVERSATION_ONLY
                        backendSnapshotRestore -> EditRestorePlan.BACKEND_SNAPSHOT
                        revert.snapshot != null && !revert.filesKnown -> EditRestorePlan.TEXT_KEEP_REVERT
                        else -> EditRestorePlan.TEXT
                    }
                    fileGuards = if (filesKept) {
                        emptyList()
                    } else if (backendSnapshotRestore) {
                        captureRevertedFileGuards(revert.files)
                    } else {
                        textRollback.map { write ->
                            EditFileGuard(write.path, write.displayPath, write.target)
                        }
                    }
                    retainedEditRevert = RetainedEditRevert(
                        sourceServerId = edit.sourceServerId,
                        fileGuards = fileGuards,
                        restorePlan = restorePlan,
                    )
                }
                artifactsBackup = clearEditedPromptArtifacts(ordinal)

                if (disposed || project.isDisposed) {
                    restoreEditAfterRejected(
                        cards = localBefore,
                        artifacts = artifactsBackup,
                        textWrites = textRollback,
                        fileGuards = fileGuards,
                        restorePlan = restorePlan,
                    )
                    return@executeOnPooledThread
                }
                val sent = AtomicBoolean(false)
                ApplicationManager.getApplication().invokeAndWait({
                    if (disposed || project.isDisposed) return@invokeAndWait
                    conversationLoader.invalidateSnapshots()
                    removeLocalPromptAndLater(source)
                    notifyTurnChangesStorageChanged()
                    if (filesKept) {
                        appendMessageActionError("session.action.warning.edit.filesKept")
                    }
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
                    restoreEditAfterRejected(
                        localBefore,
                        artifactsBackup,
                        textRollback,
                        fileGuards,
                        restorePlan,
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
                            retainedEditRevert = RetainedEditRevert(
                                sourceServerId = edit.sourceServerId,
                                fileGuards = fileGuards,
                                restorePlan = restorePlan,
                            )
                        }
                        appendMessageActionError("session.action.error.edit.uncertain")
                        observeLateEditAdmission(admission, messageId)
                        settleUncertainEditIfRequestFinished(messageId)
                        DevEcoSessionActions.forProject(project).refreshUi()
                    }
                }
            } catch (failure: Throwable) {
                log.warn("Failed to submit edited prompt for $sessionId", failure)
                if (!promptSent) {
                    if (!revertApplied && !reuseRetainedRevert) {
                        project.runInEdt {
                            if (disposed) return@runInEdt
                            editSubmitting = false
                            editUncertain = false
                            if (preexistingBackendRevert) {
                                revertPending = true
                                if (retainedEditRevert == null) {
                                    retainedEditRevert = RetainedEditRevert(
                                        sourceServerId = edit.sourceServerId,
                                        fileGuards = emptyList(),
                                        restorePlan = EditRestorePlan.KEEP_REVERT,
                                    )
                                }
                            }
                            appendEditSubmitFailure(failure)
                        }
                        return@executeOnPooledThread
                    }
                    // Nothing reached the backend prompt path, so the pre-edit
                    // files, metadata and local rows can be restored exactly.
                    val rejection = rollbackRejectedEdit(
                        localBefore,
                        artifactsBackup,
                        textRollback,
                        fileGuards,
                        restorePlan,
                    )
                    project.runInEdt {
                        if (disposed) return@runInEdt
                        when {
                            rejection.ownerMissing -> appendMessageActionError(
                                "session.action.error.edit.revertOwnerMissing",
                            )
                            rejection.fileConflicts.isNotEmpty() -> appendMessageActionError(
                                "session.action.error.turnChangesConflict",
                                rejection.fileConflicts.joinToString(", "),
                            )
                            rejection.unrevertFailure != null ->
                                appendEditRollbackError(rejection.unrevertFailure)
                            rejection.failedFiles.isNotEmpty() -> appendMessageActionError(
                                "session.action.error.turnChangesCompensation",
                                rejection.failedFiles.joinToString(", "),
                            )
                            rejection.filesKept ->
                                appendMessageActionError("session.action.error.edit.filesKeptResend")
                            rejection.keptRevert ->
                                appendMessageActionError("session.action.error.edit.rollbackUnknown")
                            failure is EditPromptException ->
                                appendMessageActionError(failure.key, failure.detail)
                            failure is TurnChangeApplyException ->
                                appendMessageActionError(failure.key, failure.detail)
                            else -> appendMessageActionError(
                                "session.action.error.edit.rollback",
                                errorMessage(failure),
                            )
                        }
                    }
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
                            editingPrompt = null
                            editUncertain = false
                            expectedEditMessageId = null
                            editAdmission = null
                            retainedEditRevert = null
                            editRequestFinishedFor = null
                        } else {
                            editUncertain = true
                            if (retainedEditRevert == null) {
                                retainedEditRevert = RetainedEditRevert(
                                    sourceServerId = edit.sourceServerId,
                                    fileGuards = fileGuards,
                                    restorePlan = restorePlan,
                                )
                            }
                            conversationLoader.refreshSnapshot("edit-uncertain")
                            observeLateEditAdmission(admission, messageId)
                            settleUncertainEditIfRequestFinished(messageId)
                        }
                        appendMessageActionError(
                            "session.action.error.edit.uncertain",
                            errorMessage(failure),
                        )
                        DevEcoSessionActions.forProject(project).refreshUi()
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
        if (!uncertainEditSettlements.add(messageId)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val accepted = queryPromptAccepted(messageId)
            val hasRevert = if (accepted == true) null else service.sessionHasRevert(sessionId)
            project.runInEdt {
                uncertainEditSettlements.remove(messageId)
                if (disposed || expectedEditMessageId != messageId) return@runInEdt
                applyEditRequestFinishedSettlement(
                    messageId = messageId,
                    accepted = accepted,
                    hasRevert = hasRevert,
                    onlyWhenUncertain = true,
                )
            }
        }
    }

    /**
     * Converges the local edit state from a finished request's query results.
     *
     * Proven admission completes the edit. A backend that confirms the revert
     * is gone releases the lock. Anything else keeps a retained revert whose
     * owner is the edit being edited, so the user can retry the query or give
     * the edit up while keeping the files.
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
        editUncertain = false
        val settlement = editRequestFinishedSettlement(accepted, hasRevert)
        if (settlement == EditRequestFinishedSettlement.RELEASE) {
            clearRetainedEditRevert("edit-request-finished")
            appendMessageActionError("session.action.error.edit.requestFinished")
            return
        }
        val owner = retainedEditRevert
            ?: editingPrompt?.let { edit ->
                RetainedEditRevert(
                    sourceServerId = edit.sourceServerId,
                    fileGuards = emptyList(),
                    restorePlan = EditRestorePlan.KEEP_REVERT,
                )
            }
        if (owner == null) {
            // A pending revert without an owner can never be retried or
            // abandoned, so it is never written.
            log.error(
                "Edit request finished without an owner for the pending revert: " +
                    "sessionId=$sessionId, messageId=$messageId",
            )
            appendMessageActionError("session.action.error.edit.revertOwnerMissing")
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
        appendMessageActionError(
            if (settlement == EditRequestFinishedSettlement.KEEP_REVERT) {
                "session.action.error.edit.keepRevert"
            } else {
                "session.action.error.edit.reconcileUnknown"
            },
        )
        DevEcoSessionActions.forProject(project).refreshUi()
    }

    /** The backend confirmed the revert is gone; local state may unlock. */
    private fun clearRetainedEditRevert(refreshReason: String) {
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
        uncertainEditSettlements.remove(messageId)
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

    private fun appendEditSubmitFailure(failure: Throwable) {
        when (failure) {
            is EditPromptException -> appendMessageActionError(failure.key, failure.detail)
            is TurnChangeApplyException -> appendMessageActionError(failure.key, failure.detail)
            else -> appendMessageActionError("session.action.error.edit.replace", errorMessage(failure))
        }
    }

    /**
     * Restores every recorded text from the target turn onward. A full before/
     * after chain is required: one missing or discontinuous link rejects the
     * whole edit instead of silently restoring a partial workspace.
     */
    private fun applyEditTextRollback(
        targetOrdinal: Int,
        cards: List<ConversationItem>,
    ): List<TurnChangeWrite> {
        val snapshots = loadTurnChanges()
        val rebuilt = reconstructTurnChangeSnapshots(cards, project.basePath)
        val ordinals = (snapshots.keys + rebuilt.keys).filter { it >= targetOrdinal }.sorted()
        if (ordinals.isEmpty()) return emptyList()
        val touches = LinkedHashMap<String, MutableList<Pair<Int, ChangeEntry>>>()
        for (ordinal in ordinals) {
            val snapshot = snapshots[ordinal]
            val stored = snapshot?.changes.orEmpty().map {
                it.copy(path = panelPath(project.basePath, it.path))
            }
            val rebuiltChanges = rebuilt[ordinal].orEmpty().map {
                it.copy(path = panelPath(project.basePath, it.path))
            }
            if (snapshot?.undone == true && stored.isNotEmpty()) {
                // The card only reverted the files it persisted. If the
                // transcript knows about additional files, their real side is
                // unknown and the whole edit must not guess.
                val storedPaths = stored.map { it.path }.toSet()
                val extra = rebuiltChanges.firstOrNull { it.path !in storedPaths }
                if (extra != null) {
                    throw EditPromptException("session.action.error.turnChangesChain", extra.path)
                }
            }
            val changes = when {
                stored.isEmpty() -> rebuiltChanges
                snapshot?.undone == true -> stored
                rebuiltChanges.isEmpty() -> stored
                else -> mergeEditTurnChanges(stored, rebuiltChanges)
            }
            changes.forEach { change ->
                touches.getOrPut(change.path) { mutableListOf() }.add(ordinal to change)
            }
        }
        val targets = ArrayList<TurnChangeTarget>(touches.size)
        for ((displayPath, entries) in touches) {
            var baseline: ChangeFileSide? = null
            var expected: ChangeFileSide? = null
            for ((ordinal, change) in entries.sortedBy { it.first }) {
                if (change.isMove) throw EditPromptException("session.action.error.turnChangesMove")
                val before = change.beforeSide()
                    ?: throw EditPromptException("session.action.error.turnChangesData")
                val after = change.afterSide()
                    ?: throw EditPromptException("session.action.error.turnChangesData")
                if (before == after) {
                    throw EditPromptException("session.action.error.turnChangesData")
                }
                if (baseline == null) baseline = before
                val previous = expected
                if (previous != null && before != previous) {
                    throw EditPromptException("session.action.error.turnChangesChain", displayPath)
                }
                expected = if (snapshots[ordinal]?.undone == true) before else after
            }
            val target = baseline
                ?: throw EditPromptException("session.action.error.turnChangesData", displayPath)
            val leave = expected
                ?: throw EditPromptException("session.action.error.turnChangesData", displayPath)
            val path = resolveTurnChangePath(project.basePath, displayPath)
                ?: throw EditPromptException("session.action.error.turnChangesPath", displayPath)
            targets += TurnChangeTarget(
                displayPath = displayPath,
                path = path,
                leave = leave,
                target = target,
                pruneEmptyParents = !target.exists,
            )
        }
        return when (val plan = planTurnChangeWrites(targets, ::readTurnChangeFile)) {
            is TurnChangeWritePlan.Apply -> {
                applyTurnFileChanges(plan.writes)
                plan.writes
            }

            TurnChangeWritePlan.NoOp -> emptyList()
            is TurnChangeWritePlan.Reject -> throw EditPromptException(
                when (plan.reason) {
                    org.deveco.code.session.panel.TurnChangeRejectReason.DUPLICATE_PATH ->
                        "session.action.error.turnChangesDuplicate"
                    org.deveco.code.session.panel.TurnChangeRejectReason.CONFLICT,
                    org.deveco.code.session.panel.TurnChangeRejectReason.MIXED_STATE,
                    -> "session.action.error.turnChangesConflict"
                },
                plan.paths.joinToString(", ").ifBlank { null },
            )
        }
    }

    /**
     * Prefer persisted complete sides, then fill a turn from the transcript.
     * Extra rebuilt paths stay in the group so an incomplete chain rejects the
     * edit instead of quietly omitting a file the tools reported.
     */
    private fun mergeEditTurnChanges(
        stored: List<ChangeEntry>,
        rebuilt: List<ChangeEntry>,
    ): List<ChangeEntry> {
        val rebuiltByPath = rebuilt.associateBy { it.path }
        val storedPaths = stored.map { it.path }.toSet()
        val merged = stored.map { change ->
            val candidate = rebuiltByPath[change.path]
            when {
                candidate == null -> change
                change.hasIdenticalSides() &&
                    candidate.hasReversibleSides() &&
                    !candidate.hasIdenticalSides() ->
                    candidate.copy(
                        path = change.path,
                        status = change.status,
                        isMove = change.isMove || candidate.isMove,
                    )
                change.hasReversibleSides() ->
                    change.copy(isMove = change.isMove || candidate.isMove)
                candidate.hasReversibleSides() -> candidate.copy(
                    path = change.path,
                    status = change.status,
                    additions = change.additions.takeIf { it >= 0 } ?: candidate.additions,
                    deletions = change.deletions.takeIf { it >= 0 } ?: candidate.deletions,
                    isMove = change.isMove || candidate.isMove,
                )
                else -> change.copy(
                    additions = change.additions.takeIf { it >= 0 } ?: candidate.additions,
                    deletions = change.deletions.takeIf { it >= 0 } ?: candidate.deletions,
                    beforeText = change.beforeText ?: candidate.beforeText,
                    afterText = change.afterText ?: candidate.afterText,
                    beforeExists = change.beforeExists ?: candidate.beforeExists,
                    afterExists = change.afterExists ?: candidate.afterExists,
                    isMove = change.isMove || candidate.isMove,
                )
            }
        }
        return merged + rebuilt.filter { it.path !in storedPaths }
    }

    /**
     * Confirmed-not-admitted path: put back the exact pre-edit disk content,
     * clear the pending revert, then restore the local rows and decorations.
     */
    private fun restoreEditAfterRejected(
        cards: List<ConversationItem>,
        artifacts: EditPromptArtifacts?,
        textWrites: List<TurnChangeWrite>,
        fileGuards: List<EditFileGuard>,
        restorePlan: EditRestorePlan,
    ) {
        val rejection = rollbackRejectedEdit(cards, artifacts, textWrites, fileGuards, restorePlan)
        project.runInEdt {
            if (disposed) return@runInEdt
            when {
                rejection.ownerMissing -> appendMessageActionError(
                    "session.action.error.edit.revertOwnerMissing",
                )
                rejection.fileConflicts.isNotEmpty() -> appendMessageActionError(
                    "session.action.error.turnChangesConflict",
                    rejection.fileConflicts.joinToString(", "),
                )
                rejection.unrevertFailure != null ->
                    appendEditRollbackError(rejection.unrevertFailure)
                rejection.failedFiles.isNotEmpty() -> appendMessageActionError(
                    "session.action.error.turnChangesCompensation",
                    rejection.failedFiles.joinToString(", "),
                )
                rejection.filesKept ->
                    appendMessageActionError("session.action.error.edit.filesKeptResend")
                rejection.keptRevert ->
                    appendMessageActionError("session.action.error.edit.rollbackUnknown")
                else -> appendMessageActionError("session.action.error.edit.resend")
            }
        }
    }

    /**
     * Confirmed-not-admitted restore shared by the explicit false return and
     * the exception path. The real file side is checked first; only a
     * conflict-free plan may clear the pending revert or write text back.
     * Local replay metadata and rows are restored for every branch.
     */
    private fun rollbackRejectedEdit(
        cards: List<ConversationItem>,
        artifacts: EditPromptArtifacts?,
        textWrites: List<TurnChangeWrite>,
        fileGuards: List<EditFileGuard>,
        restorePlan: EditRestorePlan,
    ): EditRejectionResult {
        // Every path below may keep a backend revert. That revert is only
        // usable by the edit that created it, so an owner must exist before any
        // pending state is written.
        val owner = editingPrompt?.let { edit ->
            RetainedEditRevert(
                sourceServerId = edit.sourceServerId,
                fileGuards = fileGuards,
                restorePlan = restorePlan,
            )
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
            )
            return EditRejectionResult(
                failedFiles = emptyList(),
                unrevertFailure = null,
                ownerMissing = true,
            )
        }
        retainedEditRevert = owner
        // The user may edit a file between the backend revert and the local
        // submit failure. Never run unrevert or write the old text over that
        // state; keep the current files and the backend revert. The prompt was
        // never sent, so no late admission can arrive. Ordinary sends stay
        // blocked; only this same edit may continue the retained revert.
        val conflicts = conflictingEditFileGuards(fileGuards)
        if (conflicts.isNotEmpty()) {
            restoreLocalEditState(
                cards = cards,
                artifacts = artifacts,
                uncertain = false,
                keepRevert = true,
                refresh = true,
            )
            return EditRejectionResult(
                failedFiles = emptyList(),
                unrevertFailure = null,
                fileConflicts = conflicts,
                keptRevert = true,
            )
        }
        if (restorePlan == EditRestorePlan.TEXT_KEEP_REVERT ||
            restorePlan == EditRestorePlan.KEEP_REVERT ||
            restorePlan == EditRestorePlan.CONVERSATION_ONLY
        ) {
            val failedFiles = if (restorePlan == EditRestorePlan.KEEP_REVERT || textWrites.isEmpty()) {
                emptyList()
            } else {
                restoreTurnFiles(textWrites.asReversed())
            }
            restoreLocalEditState(
                cards = cards,
                artifacts = artifacts,
                uncertain = false,
                keepRevert = true,
                refresh = true,
            )
            return EditRejectionResult(
                failedFiles = failedFiles,
                unrevertFailure = null,
                keptRevert = true,
                filesKept = restorePlan == EditRestorePlan.CONVERSATION_ONLY,
            )
        }
        // Clear the backend revert first. If it cannot be cleared, the backend
        // file state is unknown; never compensate files in that state. The
        // prompt was not sent, so restoring local rows and replay metadata is
        // still safe; keep the retained revert for an explicit retry/cancel.
        val unrevert = runCatching { service.unrevertSession(sessionId) }
        val unrevertFailure = unrevert.exceptionOrNull()
        if (unrevertFailure != null) {
            log.warn("Failed to clear edit revert for $sessionId", unrevertFailure)
            // The prompt never reached the backend. Restore the local rows and
            // metadata even when the revert cleanup failed, so this branch does
            // not strand the editor in an editUncertain state without an ACP
            // request that could ever finish it. Keep the current files and the
            // retained revert; only the same edit may continue.
            restoreLocalEditState(
                cards = cards,
                artifacts = artifacts,
                uncertain = false,
                keepRevert = true,
                refresh = true,
            )
            return EditRejectionResult(
                failedFiles = emptyList(),
                unrevertFailure = unrevertFailure,
                keptRevert = true,
            )
        }
        val failedFiles = if (restorePlan == EditRestorePlan.BACKEND_SNAPSHOT || textWrites.isEmpty()) {
            emptyList()
        } else {
            restoreTurnFiles(textWrites.asReversed())
        }
        restoreLocalEditState(
            cards = cards,
            artifacts = artifacts,
            uncertain = false,
            keepRevert = false,
            refresh = false,
        )
        return EditRejectionResult(failedFiles, null)
    }

    private fun canSafelyReleaseRetainedRevert(restorePlan: EditRestorePlan): Boolean =
        restorePlan == EditRestorePlan.BACKEND_SNAPSHOT ||
            restorePlan == EditRestorePlan.TEXT ||
            restorePlan == EditRestorePlan.CONVERSATION_ONLY

    /**
     * Re-creates the pending revert with an empty file range. The conversation
     * boundary stays in place, while a later cancel/unrevert cannot touch the
     * worktree. Used when the current files must win over artifact rollback.
     */
    private fun forceConversationOnlyRevert(
        sessionId: String,
        messageId: String,
        failureDetail: String? = null,
    ): DevEcoHttpApi.RevertResult {
        val result = try {
            service.revertMessage(
                sessionId = sessionId,
                messageId = messageId,
                skipFiles = true,
            )
        } catch (failure: Throwable) {
            log.warn("Failed to create conversation-only revert for $sessionId", failure)
            throw EditPromptException(
                "session.action.error.edit.conflict",
                failureDetail ?: errorMessage(failure),
            )
        }
        if (!result.applied) throw EditPromptException("session.action.error.edit.revertMissing")
        return result
    }

    private fun captureRevertedFileGuards(files: List<String>): List<EditFileGuard> =
        files.map { file ->
            val path = resolveTurnChangePath(project.basePath, file)
            EditFileGuard(path, file, path?.let(::readTurnChangeFile))
        }

    private fun conflictingEditFileGuards(guards: List<EditFileGuard>): List<String> =
        conflictingEditFiles(guards, ::readTurnChangeFile)

    private fun restoreLocalEditState(
        cards: List<ConversationItem>,
        artifacts: EditPromptArtifacts?,
        uncertain: Boolean,
        keepRevert: Boolean,
        refresh: Boolean,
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
                expectedEditMessageId = null
                editAdmission = null
                editRequestFinishedFor = null
                appendMessageActionError("session.action.error.edit.revertOwnerMissing")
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
                retainedEditRevert = null
                editRequestFinishedFor = null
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
        clickedChanges: List<ChangeEntry>,
        requestedUndone: Boolean,
    ) {
        if (prompt.internalOnly) return
        clearTurnChangeError(prompt.id)
        if (isTurnActive || serverTurn) {
            showTurnChangeError(prompt, "session.action.error.busy")
            return
        }
        if (revertPending || editSubmitting || editUncertain) {
            showTurnChangeError(prompt, "session.action.error.turnChangesPending")
            return
        }
        if (prompt.id in undoingTurnPromptIds) return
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
                val sourceChanges = stored?.changes
                    ?.takeIf { it.isNotEmpty() }
                    ?: clickedChanges
                if (sourceChanges.isEmpty()) {
                    showTurnChangeError(prompt, "session.action.error.turnChangesData")
                    finishTurnUndo(prompt.id, succeeded = false)
                    return@executeOnPooledThread
                }
                val resolved = resolveCardTurnChanges(sourceChanges, cards, ordinal)
                if (resolved is TurnChangeUndoResolution.Rejected) {
                    // Nothing is written and the card is not marked undone: a
                    // partial revert must never look like a successful one.
                    log.warn(
                        "Turn change rejected before write: session=$sessionId ordinal=$ordinal " +
                            "key=${resolved.key} detail=${resolved.detail}",
                    )
                    showTurnChangeError(prompt, resolved.key, resolved.detail)
                    finishTurnUndo(prompt.id, succeeded = false)
                    return@executeOnPooledThread
                }
                val resolvedChanges = (resolved as TurnChangeUndoResolution.Ready).changes
                val direction = stored?.undone ?: requestedUndone
                log.info(
                    "Turn change request: session=$sessionId ordinal=$ordinal " +
                        "undo=${!direction} files=${resolvedChanges.map { it.path }}",
                )
                val targets = ArrayList<TurnChangeTarget>(resolvedChanges.size)
                for (change in resolvedChanges) {
                    if (change.isMove) {
                        showTurnChangeError(prompt, "session.action.error.turnChangesMove")
                        finishTurnUndo(prompt.id, succeeded = false)
                        return@executeOnPooledThread
                    }
                    val leave = change.leaveSide(direction)
                    val target = change.targetSide(direction)
                    if (!change.hasReversibleSides() || leave == null || target == null) {
                        showTurnChangeError(prompt, "session.action.error.turnChangesData")
                        finishTurnUndo(prompt.id, succeeded = false)
                        return@executeOnPooledThread
                    }
                    if (leave == target) {
                        log.warn(
                            "Turn change has identical sides and cannot be applied: " +
                                "session=$sessionId ordinal=$ordinal path=${change.path}",
                        )
                        showTurnChangeError(prompt, "session.action.error.turnChangesData")
                        finishTurnUndo(prompt.id, succeeded = false)
                        return@executeOnPooledThread
                    }
                    val path = resolveTurnChangePath(project.basePath, change.path)
                    if (path == null) {
                        showTurnChangeError(prompt, "session.action.error.turnChangesPath", change.path)
                        finishTurnUndo(prompt.id, succeeded = false)
                        return@executeOnPooledThread
                    }
                    targets += TurnChangeTarget(
                        displayPath = change.path,
                        path = path,
                        leave = leave,
                        target = target,
                        pruneEmptyParents = !target.exists && change.resolvedBeforeExists() == false,
                    )
                }
                when (val plan = planTurnChangeWrites(targets, ::readTurnChangeFile)) {
                    is TurnChangeWritePlan.Apply -> {
                        log.info(
                            "Applying turn change: session=$sessionId ordinal=$ordinal " +
                                "undo=${!direction} files=${plan.writes.map { it.displayPath }}",
                        )
                        applyTurnFileChanges(plan.writes)
                    }

                    TurnChangeWritePlan.NoOp -> log.info(
                        "Turn change already at target: session=$sessionId ordinal=$ordinal " +
                            "undo=${!direction}",
                    )

                    is TurnChangeWritePlan.Reject -> {
                        log.warn(
                            "Turn change rejected: session=$sessionId ordinal=$ordinal " +
                                "undo=${!direction} reason=${plan.reason} paths=${plan.paths}",
                        )
                        val key = when (plan.reason) {
                            org.deveco.code.session.panel.TurnChangeRejectReason.DUPLICATE_PATH ->
                                "session.action.error.turnChangesDuplicate"
                            org.deveco.code.session.panel.TurnChangeRejectReason.CONFLICT,
                            org.deveco.code.session.panel.TurnChangeRejectReason.MIXED_STATE,
                            -> "session.action.error.turnChangesConflict"
                        }
                        showTurnChangeError(prompt, key, plan.paths.joinToString(", ").ifBlank { null })
                        finishTurnUndo(prompt.id, succeeded = false)
                        return@executeOnPooledThread
                    }
                }
                if (ordinal >= 0) markTurnChangesUndone(ordinal, !direction)
                finishTurnUndo(prompt.id, succeeded = true)
            } catch (failure: TurnChangeApplyException) {
                log.warn("Failed to compensate turn changes for $sessionId", failure)
                showTurnChangeError(prompt, failure.key, failure.detail)
                finishTurnUndo(prompt.id, succeeded = false)
            } catch (failure: Throwable) {
                log.warn("Failed to change turn files for $sessionId", failure)
                showTurnChangeError(prompt, "session.action.error.turnChanges", errorMessage(failure))
                finishTurnUndo(prompt.id, succeeded = false)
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

    private fun clearTurnChangeError(promptId: String) {
        project.runInEdt {
            if (!disposed) turnChangeErrors.remove(promptId)
        }
    }

    /**
     * Resolves the turn's full change group before anything touches disk.
     *
     * Cards persisted by older builds may only carry hunk text, and a card can
     * also miss a path the transcript reports for the same turn. The turn is
     * always rebuilt so an extra path joins the group, and a path that cannot
     * be completed safely rejects the whole turn: reverting fewer files than
     * the turn changed must never be reported as success.
     */
    private fun resolveCardTurnChanges(
        changes: List<ChangeEntry>,
        cards: List<ConversationItem>,
        ordinal: Int,
    ): TurnChangeUndoResolution {
        if (ordinal < 0) return TurnChangeUndoResolution.Ready(changes)
        val rebuilt = reconstructTurnChangeSnapshots(cards, project.basePath)[ordinal].orEmpty()
        return resolveTurnChangesForUndo(
            stored = changes,
            rebuilt = rebuilt,
            basePath = project.basePath,
        )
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

    /**
     * Applies the planned file switches through VFS so open editors and the
     * project tree see the result. The current content was validated by the
     * caller; every applied write keeps its real pre-write side for an
     * in-memory, reverse-order compensation.
     */
    private fun applyTurnFileChanges(writes: List<TurnChangeWrite>) {
        val applied = ArrayList<TurnChangeWrite>(writes.size)
        try {
            runFileWriteAction {
                val documents = writes.associate { write -> write.path to documentFor(write.path) }
                val unsaved = writes.mapNotNull { write ->
                    val document = documents[write.path]
                    write.displayPath.takeIf {
                        document != null &&
                            FileDocumentManager.getInstance().isDocumentUnsaved(document)
                    }
                }
                if (unsaved.isNotEmpty()) {
                    throw TurnChangeApplyException(
                        "session.action.error.turnChangesUnsaved",
                        unsaved.distinct().joinToString(", "),
                    )
                }
                writes.forEach { write ->
                    val document = documents[write.path]
                    if (write.target.exists) {
                        val text = write.target.text
                            ?: throw IllegalStateException(
                                MyMessageBundle.message(
                                    "session.action.error.turnChangesData",
                                ),
                            )
                        writeTurnFileText(write.path, text)
                        applied += write
                        document?.let { FileDocumentManager.getInstance().reloadFromDisk(it) }
                    } else {
                        deleteTurnFile(write.path, write.pruneEmptyParents)
                        applied += write
                    }
                }
            }
        } catch (failure: Throwable) {
            val failed = restoreTurnFiles(applied.asReversed())
            if (failed.isEmpty()) throw failure
            throw TurnChangeApplyException(
                "session.action.error.turnChangesCompensation",
                failed.joinToString(", "),
            )
        }
    }

    private fun documentFor(path: Path) = runCatching {
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(path.toFile())
            ?.let { FileDocumentManager.getInstance().getDocument(it) }
    }.getOrNull()

    /** Rewrites the real pre-operation side; returns files whose restore failed. */
    private fun restoreTurnFiles(writes: Collection<TurnChangeWrite>): List<String> {
        val failed = ArrayList<String>()
        runCatching {
            runFileWriteAction {
                for (write in writes) {
                    runCatching {
                        if (write.backup.exists) {
                            val text = write.backup.text
                                ?: throw IllegalStateException("Missing backup text: ${write.displayPath}")
                            writeTurnFileText(write.path, text)
                        } else {
                            deleteTurnFile(write.path, pruneEmptyParents = true)
                        }
                    }.onFailure { failure ->
                        log.warn("Failed to restore ${write.displayPath}", failure)
                        failed += write.displayPath
                    }
                }
            }
        }.onFailure { failure ->
            log.warn("Failed to enter write action while compensating turn changes", failure)
            writes.forEach { write ->
                if (write.displayPath !in failed) failed += write.displayPath
            }
        }
        return failed
    }

    private fun deleteTurnFile(path: Path, pruneEmptyParents: Boolean) {
        val fileSystem = LocalFileSystem.getInstance()
        val file = fileSystem.refreshAndFindFileByIoFile(path.toFile())
        if (file == null) {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw IllegalStateException("Cannot delete file: $path")
            }
            path.parent?.let { fileSystem.refreshAndFindFileByIoFile(it.toFile()) }
            return
        }
        if (file.isDirectory) throw IllegalStateException("Cannot delete a directory: $path")
        file.delete(this)
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw IllegalStateException("Cannot delete file: $path")
        if (pruneEmptyParents) {
            pruneEmptyTurnChangeParents(path.parent)
        } else {
            path.parent?.let { fileSystem.refreshAndFindFileByIoFile(it.toFile()) }
        }
    }

    /**
     * Removes the directories an added file lived in once they are empty.
     * Never touches the project root, and stops at the first non-empty or
     * unreadable ancestor.
     */
    private fun pruneEmptyTurnChangeParents(start: Path?) {
        val root = project.basePath
            ?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
            ?: return
        var directory = start?.toAbsolutePath()?.normalize() ?: return
        val fileSystem = LocalFileSystem.getInstance()
        var lastRemoved: Path? = null
        while (directory != root && directory.startsWith(root)) {
            val virtual = runCatching {
                fileSystem.refreshAndFindFileByIoFile(directory.toFile())
            }.getOrNull() ?: break
            if (!virtual.isDirectory || virtual.children.isNotEmpty()) break
            virtual.delete(this)
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) break
            lastRemoved = directory
            directory = directory.parent ?: break
        }
        val removed = lastRemoved
        if (removed != null) {
            runCatching {
                fileSystem.refreshAndFindFileByIoFile((removed.parent ?: root).toFile())
            }
        }
    }

    private fun writeTurnFileText(path: Path, text: String) {
        writeTurnFileContent(path, text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeTurnFileContent(path: Path, content: ByteArray) {
        val fileSystem = LocalFileSystem.getInstance()
        path.parent?.let { Files.createDirectories(it) }
        val parent = path.parent?.let { parentPath ->
            fileSystem.refreshAndFindFileByIoFile(parentPath.toFile())
                ?: throw IllegalStateException("Cannot open parent directory: $parentPath")
        } ?: throw IllegalStateException("Cannot resolve parent directory for $path")
        val name = path.fileName?.toString()
            ?: throw IllegalStateException("Cannot resolve file name for $path")
        val file = parent.findChild(name) ?: parent.createChildData(this, name)
        file.setBinaryContent(content)
    }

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
            val messageId = expectedEditMessageId
            if (messageId != null) {
                if (editRequestFinishedFor == messageId) {
                    settleUncertainEditIfRequestFinished(messageId)
                } else {
                    ApplicationManager.getApplication().executeOnPooledThread {
                        if (queryPromptAccepted(messageId) == true) {
                            completeUncertainEdit(messageId, "edit-admission-reattached")
                        }
                    }
                }
            }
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
        sendPromptInternal(draft, messageId, allowDuringEdit = false)

    private fun sendPromptInternal(
        draft: PromptDraft,
        messageId: String?,
        allowDuringEdit: Boolean,
        onRequestFinished: (() -> Unit)? = null,
    ): Boolean {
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
        if (pendingPromptSendBlockedByEditState(editSubmitting, editUncertain, revertPending)) return false
        val pending = chatSession.pendingPromptDraft ?: return false
        chatSession.pendingPromptDraft = null
        revertPending = false
        retainedEditRevert = null
        return promptTurn.submitPending(pending, draft)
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

    fun openFileAtLine(path: String, line: Int, endLine: Int? = null) =
        sessionContext.openFileAtLine(path, line, endLine)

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
        editTracker.clear()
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
        (toolItemFrom(request.toolCall) as? ConversationItem.Assistant.ToolItem.FileMutation)
            ?.let(editTracker::captureFromPermission)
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

    private fun appendMessageActionNotice(text: String) {
        project.runInEdt {
            if (!disposed) conversationThread.appendSystemNotice(text)
        }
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
        key.startsWith("session.action.error.turnChanges") ||
            key == "session.action.warning.edit.filesKept" ||
            key == "session.action.error.edit.filesKeptResend" ||
            key == "session.action.error.edit.conflict" ||
            key == "session.action.error.edit.resend" ||
            key == "session.action.error.edit.rollback" ||
            key == "session.action.error.edit.rollbackUnknown"

    private fun appendEditRollbackError(failure: Throwable) {
        val detail = errorMessage(failure).trim()
        if (detail.isNotEmpty()) {
            appendMessageActionError("session.action.error.edit.rollback", detail)
        } else {
            appendMessageActionError("session.action.error.edit.rollbackUnknown")
        }
    }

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
