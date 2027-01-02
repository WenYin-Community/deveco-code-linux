package org.deveco.code.acp

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionRequest
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionConfigOption
import com.agentclientprotocol.model.SessionInfo
import com.agentclientprotocol.model.StopReason
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CancellationException
import org.deveco.code.search.GlobalSearchResult
import org.deveco.code.session.SESSION_REFRESH_TOPIC
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.SessionTitlePolicy
import org.deveco.code.session.ledger.ExternalFileCapture
import org.deveco.code.session.ledger.FileCaptureProtocol
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.replay.latestTerminalAssistantAfter
import org.deveco.code.settings.ImprovementConsentSync
import org.deveco.code.sidebar.SessionStatusTracker
import org.deveco.code.skill.market.ProjectSkillMigration
import org.deveco.code.skill.market.SkillMarketAutoUpdater
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Project-level facade over the shared [SharedAcpBackend].
 *
 * One `deveco acp` subprocess per IDE is owned by the app-level backend and
 * shared across all open projects; this service keeps what is genuinely
 * per-project (listeners, permission handlers, status tracking, the IDE MCP
 * endpoint, this project's working directory) and delegates every connection
 * operation to the shared backend, which routes session updates and permission
 * requests back here by session id.
 *
 * Also a Disposer anchor: the IDE MCP session and the backend attachment are
 * its children, torn down by the tree on project close — dispose() is empty.
 *
 * Declared as a projectService in plugin.xml (not a light service): see the
 * service declarations there for the dynamic-reload rationale.
 */
@OptIn(UnstableApi::class)
class AcpClientService(val project: Project) : Disposable {

    companion object {
        private val log = Logger.getInstance(AcpClientService::class.java)

        /** Upper bound for connect-class HTTP timeouts (see mcpTimeoutSeconds). */
        private const val MCP_HTTP_TIMEOUT_CAP_SECONDS = 300L
    }

    private val shared = ApplicationManager.getApplication().getService(SharedAcpBackend::class.java)

    private val sessionListeners = CopyOnWriteArrayList<(AcpSessionUpdate) -> Unit>()
    private val queuePositionListeners =
        CopyOnWriteArrayList<(String, SessionStatusInfo) -> Unit>()
    private val permissionHandlers =
        CopyOnWriteArrayList<suspend (RequestPermissionRequest) -> RequestPermissionResponse?>()
    private val elicitationHandlers =
        CopyOnWriteArrayList<suspend (ElicitationRequest) -> ElicitationResponse?>()

    // Lives on the shared backend so mutations are serialized across projects.
    internal val backendMutationLock get() = shared.backendMutationLock

    private val sessionStatusTracker = SessionStatusTracker()

    // child session id → parent, learned from dispatch updates and resyncs; the
    // status stream carries child ids only, so this is the routing table.
    private val childParents = ConcurrentHashMap<String, String>()
    private val busyChildren = ConcurrentHashMap.newKeySet<String>()

    // Settled since last seen busy; idle events and resync repairs overlap.
    private val settledChildren = ConcurrentHashMap.newKeySet<String>()

    // Children whose idle arrived while a descendant still ran; the last
    // descendant's settle drains them, so no partial result merges early.
    private val deferredSettles = ConcurrentHashMap.newKeySet<String>()

    // Sessions proven to have no parent, so their busy events must not trigger
    // resyncs; never cleared — an idle session is absent from the busy-only
    // probe by design, and clearing would unlearn every not-currently-busy root.
    private val rootOnlySessions = ConcurrentHashMap.newKeySet<String>()

    private val backgroundSettledHandlers = CopyOnWriteArrayList<(String, String, String?) -> Unit>()

    /**
     * Called when a subagent leaves the backend's busy set with a finalized
     * terminal state ("completed", "error", or "cancelled"). Unfinalized or
     * unreadable outcomes never reach the handlers — folding those would
     * settle a card on a transient condition the next event disproves.
     */
    fun addBackgroundSettledHandler(handler: (childSessionId: String, state: String, finalText: String?) -> Unit) {
        backgroundSettledHandlers.add(handler)
    }

    fun removeBackgroundSettledHandler(
        handler: (childSessionId: String, state: String, finalText: String?) -> Unit,
    ) {
        backgroundSettledHandlers.remove(handler)
    }

    private val ideMcpSession = IdeMcpSession(project)

    init {
        Disposer.register(this, ideMcpSession)
    }

    /** This project's claim on the shared backend; null while disconnected. */
    @Volatile
    private var attachment: SharedAcpBackend.Attachment? = null

    /**
     * Set once the one-shot project-skill migration gate has been passed
     * (settled, failed or timed out); at most one prompt per project waits.
     */
    @Volatile
    private var skillMigrationGatePassed = false

    fun isSessionRunning(sessionId: String): Boolean = sessionStatusTracker.isRunning(sessionId)

    fun startedAt(sessionId: String): Long? = sessionStatusTracker.startedAt(sessionId)

    fun runningSnapshot(): Map<String, Long> = sessionStatusTracker.snapshot()

    /** Distinct conversations with work in flight in this project. */
    fun runningConversationCount(): Int = runningSessionsCount(runningSnapshot().keys, extraRunningIds())

    fun lastDurationSnapshot(): Map<String, Long> = sessionStatusTracker.lastDurationSnapshot()

    // Multi-subscriber: every window's session list registers; a single-slot
    // setter let the last-composed window steal updates and freeze the others.
    private val runningChangedListeners = CopyOnWriteArrayList<() -> Unit>()
    private val sessionDoneListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val promptOutcomeListeners = CopyOnWriteArrayList<(String, ActivityResult) -> Unit>()
    private val serverTurnDoneListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val abnormalChangedListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val sessionTitleListeners = CopyOnWriteArrayList<(String, String) -> Unit>()
    private val vcsUpdatedListeners = CopyOnWriteArrayList<() -> Unit>()
    private val vcsIndexUpdatedListeners = CopyOnWriteArrayList<() -> Unit>()
    // Mirrors the TUI's synced session store: session.updated titles stay
    // authoritative even when a subsequent session list is briefly stale.
    private val liveSessionTitles = ConcurrentHashMap<String, String>()
    // First-prompt titles cover the gap before the backend generates a title.
    // A server title always wins and clears this entry.
    private val provisionalSessionTitles = ConcurrentHashMap<String, String>()

    init {
        sessionStatusTracker.onChanged = { runningChangedListeners.toList().forEach { it() } }
        sessionStatusTracker.onSessionDone = { id -> sessionDoneListeners.toList().forEach { it(id) } }
    }

    fun addOnRunningChanged(callback: () -> Unit) {
        runningChangedListeners.add(callback)
    }

    fun removeOnRunningChanged(callback: () -> Unit) {
        runningChangedListeners.remove(callback)
    }

    fun addOnSessionDone(callback: (String) -> Unit) {
        sessionDoneListeners.add(callback)
    }

    fun removeOnSessionDone(callback: (String) -> Unit) {
        sessionDoneListeners.remove(callback)
    }

    /**
     * Reports the terminal domain result of a client-initiated prompt as the
     * same [ActivityResult] the session UI consumes. Turns whose session was
     * closed mid-prompt are not reported: upstream classifies them as
     * [ActivityResult.Completed], and a desktop toast for a gone session is
     * noise.
     */
    internal fun addPromptOutcomeListener(listener: (String, ActivityResult) -> Unit) {
        promptOutcomeListeners.add(listener)
    }

    internal fun removePromptOutcomeListener(listener: (String, ActivityResult) -> Unit) {
        promptOutcomeListeners.remove(listener)
    }

    /**
     * A server-driven root turn (no client prompt RPC) settled. Such turns have
     * no prompt outcome, so the notifier needs this separate signal.
     */
    fun addServerTurnDoneListener(listener: (String) -> Unit) {
        serverTurnDoneListeners.add(listener)
    }

    fun removeServerTurnDoneListener(listener: (String) -> Unit) {
        serverTurnDoneListeners.remove(listener)
    }

    fun addOnAbnormalChanged(callback: (String) -> Unit) {
        abnormalChangedListeners.add(callback)
    }

    fun removeOnAbnormalChanged(callback: (String) -> Unit) {
        abnormalChangedListeners.remove(callback)
    }

    fun addOnSessionTitleChanged(callback: (String, String) -> Unit) {
        sessionTitleListeners.add(callback)
    }

    fun removeOnSessionTitleChanged(callback: (String, String) -> Unit) {
        sessionTitleListeners.remove(callback)
    }

    internal fun addOnVcsUpdated(callback: () -> Unit) {
        vcsUpdatedListeners.add(callback)
    }

    internal fun removeOnVcsUpdated(callback: () -> Unit) {
        vcsUpdatedListeners.remove(callback)
    }

    /** Index-only changes refresh the index-derived ranges without re-reading VCS info. */
    internal fun addOnVcsIndexUpdated(callback: () -> Unit) {
        vcsIndexUpdatedListeners.add(callback)
    }

    internal fun removeOnVcsIndexUpdated(callback: () -> Unit) {
        vcsIndexUpdatedListeners.remove(callback)
    }

    fun sessionTitle(sessionId: String): String? =
        liveSessionTitles[sessionId] ?: provisionalSessionTitles[sessionId]

    internal fun setProvisionalSessionTitle(sessionId: String, title: String) {
        if (title.isBlank() || SessionTitlePolicy.isUntitled(title)) return
        provisionalSessionTitles[sessionId] = title
    }

    internal fun clearProvisionalSessionTitle(sessionId: String) {
        provisionalSessionTitles.remove(sessionId)
    }

    private fun publishAbnormalChanged(sessionId: String) {
        abnormalChangedListeners.toList().forEach { it(sessionId) }
    }

    fun cancelSession(sessionId: String) {
        shared.cancelPromptIfLive(sessionId)
    }

    /**
     * True when the session was closed at protocol level (e.g. by delete)
     * and not re-loaded since; used to attribute late prompt failures to
     * teardown instead of surfacing them as IDE errors.
     */
    internal fun isSessionClosed(sessionId: String): Boolean = shared.isSessionClosed(sessionId)

    @Synchronized
    fun connect(): Boolean {
        if (attachment == null) {
            val token = shared.attach(this)
            try {
                // Parented on this service — project disposal detaches even if
                // disconnect() is never called.
                Disposer.register(this, token)
                attachment = token
            } catch (e: Exception) {
                // The project was disposed while attaching — drop the claim.
                token.dispose()
                log.warn("Cannot attach to the shared ACP backend", e)
                return false
            }
        }
        val connected = shared.ensureConnection()
        // The stream resyncs when it opens, which happens on the first project
        // only; a project attaching later needs its own pass. resyncSubagents
        // is async and self-serializing onto the status worker.
        if (connected) {
            resyncSubagents()
            // A privacy choice made while signed out is retried here once an account
            // is readable; off the caller thread so connect() never blocks the EDT.
            ApplicationManager.getApplication().executeOnPooledThread { ImprovementConsentSync.flush() }
            // One-shot project-skill migration starts when THIS project confirms the
            // backend is usable (a global connection event would miss later projects).
            ProjectSkillMigration.ensureStarted(project)
            // Skill-market background chain (design §5): once per IDE session after
            // the first successful connect — pooled and throttled.
            SkillMarketAutoUpdater.onFirstBackendReady(project)
        }
        return connected
    }

    fun connectionState(): SharedAcpBackend.ConnectionState = shared.connectionState()

    fun statusText(): String = shared.statusText()

    fun reconnect(): Boolean {
        cachedCommands = emptyList()
        return shared.reconnect()
    }

    @Synchronized
    fun disconnect() {
        cachedCommands = emptyList()
        val token = attachment ?: return
        attachment = null
        Disposer.dispose(token)
    }

    fun listSessions(): List<SessionInfo> {
        val sessions = requireClient().listSessions(workingDirectory())
        log.debug("listSessions: ${sessions.size} sessions for cwd=${Path.of(workingDirectory()).fileName}")
        return sessions.map { info ->
            val title = sessionTitle(info.sessionId.value) ?: return@map info
            if (title == info.title) info else info.copy(title = title)
        }
    }

    fun activeSessionIds(): Set<String>? {
        val api = shared.httpApi() ?: return null
        return try {
            api.activeSessionIds(workingDirectory())
        } catch (e: Exception) {
            log.warn("Failed to fetch active session ids", e)
            null
        }
    }

    internal fun archiveSession(sessionId: String) {
        val api = requireHttpApi()
        api.archiveSession(sessionId, workingDirectory(), System.currentTimeMillis())
        runCatching { shared.closeSessionIfLive(sessionId) }
            .onFailure { log.warn("Archived session but failed to close its ACP runtime $sessionId", it) }
    }

    internal fun renameSession(sessionId: String, title: String) {
        requireHttpApi().renameSession(sessionId, workingDirectory(), title)
        publishSessionTitle(sessionId, title)
    }

    internal fun unarchiveSession(sessionId: String) {
        requireHttpApi().unarchiveSession(sessionId, workingDirectory())
    }

    internal fun mcpServerStatuses(): List<DevEcoHttpApi.McpServerStatus> =
        shared.httpApi()?.mcpServers(workingDirectory()).orEmpty()

    internal fun setMcpServerEnabled(name: String, enabled: Boolean) {
        requireHttpApi().setMcpServerEnabled(name, workingDirectory(), enabled)
    }

    internal fun addMcpServer(name: String, config: kotlinx.serialization.json.JsonObject) {
        requireHttpApi().addMcpServer(name, config, workingDirectory())
    }

    // ---- MCP settings management (dedicated endpoints; no instance disposal) ----

    internal fun mcpDetail(reveal: Boolean = false): List<DevEcoHttpApi.McpServerDetail> =
        shared.httpApi()?.mcpDetail(workingDirectory(), reveal).orEmpty()

    internal fun mcpTools(name: String): DevEcoHttpApi.McpToolsResponse? =
        shared.httpApi()?.mcpTools(name, workingDirectory())

    internal fun putMcp(name: String, config: kotlinx.serialization.json.JsonObject): DevEcoHttpApi.McpStatusInfo {
        val timeout = mcpTimeoutSeconds(config)
        return requireHttpApi().putMcp(name, config, workingDirectory(), timeout)
    }

    internal fun setMcpEnabled(
        name: String,
        enabled: Boolean,
        config: kotlinx.serialization.json.JsonObject? = null,
    ): DevEcoHttpApi.McpStatusInfo {
        // The backend's setEnabled re-connects enabled entries through
        // mcp.add — the same connect-class budget as putMcp/reconnectMcp, not
        // the 30s default (a slower entry timeout would be misreported as a
        // failed toggle while the backend is still connecting). The batch
        // apply passes the already-loaded entry config so N toggles need no
        // extra detail round-trip per server; the fallback fetch is masked
        // too — only the numeric timeout is read (same as reconnectMcp), so
        // no reveal pull ever happens here.
        val timeout = mcpTimeoutSeconds(config ?: mcpDetail(reveal = false).firstOrNull { it.name == name }?.config)
        return requireHttpApi().setMcpEnabled(name, enabled, workingDirectory(), timeout)
    }

    internal fun deleteMcp(name: String): Boolean = requireHttpApi().deleteMcp(name, workingDirectory())

    internal fun reconnectMcp(name: String) {
        // Masked detail suffices — only the numeric timeout field is read (the
        // mask replaces sensitive string values only); reveal would pull every
        // server's secrets into memory for no reason. Edit prefill (FR-4)
        // remains the only reveal consumer.
        val timeout = mcpTimeoutSeconds(mcpDetail(reveal = false).firstOrNull { it.name == name }?.config)
        requireHttpApi().connectMcp(name, workingDirectory(), timeout)
    }

    // ---- MCP OAuth authentication (FR-8): authenticate waits out the whole
    // browser window on DevEcoHttpApi's OAUTH_AUTH_TIMEOUT default — never the
    // 30s the other MCP calls use; the manual start/callback steps take the
    // connect-class budget below because the callback also creates and stores
    // the connection ----

    internal fun mcpAuthStart(name: String): DevEcoHttpApi.McpAuthStartInfo =
        requireHttpApi().mcpAuthStart(name, workingDirectory(), authFlowTimeout(name))

    internal fun mcpAuthCallback(name: String, code: String): DevEcoHttpApi.McpStatusInfo =
        requireHttpApi().mcpAuthCallback(name, code, workingDirectory(), authFlowTimeout(name))

    internal fun mcpAuthenticate(name: String): DevEcoHttpApi.McpStatusInfo =
        requireHttpApi().mcpAuthenticate(name, workingDirectory())

    internal fun mcpAuthRemove(name: String) {
        requireHttpApi().mcpAuthRemove(name, workingDirectory())
    }

    /** Connect-class HTTP budget for the manual OAuth steps (§13.2 formula on
     *  the masked config — only the numeric timeout is read): finishAuth
     *  exchanges the code and then createAndStores the connection, so a slow
     *  server's connect must not be misreported as failure by the 30s default
     *  while the backend still finishes it. */
    private fun authFlowTimeout(name: String): Long =
        mcpTimeoutSeconds(mcpDetail(reveal = false).firstOrNull { it.name == name }?.config)

    /** HTTP timeout for connect-class calls: max(35s, entry timeout + 5s),
     *  design doc §13.2. The config `timeout` is in MILLISECONDS (schema:
     *  "Timeout in ms for MCP server requests", default 5000) — convert to
     *  seconds before the formula, or a 30000ms entry would yield a
     *  30005-second HTTP timeout. Capped so a huge entry timeout cannot pin
     *  the request (and the busy settings page) forever; past the cap the
     *  operation is reported as failed even though the backend may still
     *  finish it. */
    private fun mcpTimeoutSeconds(config: kotlinx.serialization.json.JsonObject?): Long {
        val entryTimeoutMs = config?.get("timeout")
            ?.let { it as? kotlinx.serialization.json.JsonPrimitive }
            ?.content?.toLongOrNull() ?: return 35
        return minOf(maxOf(35, entryTimeoutMs / 1000 + 5), MCP_HTTP_TIMEOUT_CAP_SECONDS)
    }

    internal fun modelCatalog(): List<DevEcoHttpApi.ModelInfo> = shared.httpApi()?.models(workingDirectory()).orEmpty()

    // Readiness probe forwarded to DevEcoHttpApi.isHealthy(). Null httpApi
    // (service not connected) folds to false, matching modelCatalog()'s null
    // fold to emptyList above.
    internal fun isHealthy(): Boolean = shared.httpApi()?.isHealthy() ?: false

    internal fun availableProviders(): List<DevEcoHttpApi.ProviderInfo> {
        if (shared.httpApi() == null) log.warn("availableProviders: httpApi is null (service not connected)")
        val result = shared.httpApi()?.availableProviders(workingDirectory()).orEmpty()
        log.debug("availableProviders: returned ${result.size} providers: ${result.map { "${it.id}(${it.name})" }}")
        return result
    }

    internal fun availableProviderModels(providerId: String): List<DevEcoHttpApi.ProviderModelInfo> =
        shared.httpApi()?.availableProviderModels(providerId, workingDirectory()).orEmpty()

    internal fun customProviderIds(): Set<String> = shared.httpApi()?.customProviderIds().orEmpty()

    internal fun customProviderNpms(): Map<String, String> = shared.httpApi()?.customProviderNpms().orEmpty()

    /** Reverse-request ownership follows the window whose editor the user opened last. */
    internal fun claimSession(sessionId: String) {
        shared.claimRoute(this, sessionId)
    }

    internal fun pendingQuestions(): List<DevEcoHttpApi.PendingQuestion> =
        runCatching { shared.httpApi()?.pendingQuestions(workingDirectory()).orEmpty() }.getOrDefault(emptyList())

    internal fun replyQuestion(requestID: String, answers: List<List<String>>) {
        runCatching { shared.httpApi()?.replyQuestion(requestID, answers, workingDirectory()) }
            .onFailure { log.warn("question reply failed: requestID=$requestID", it) }
    }

    internal fun rejectQuestion(requestID: String) {
        runCatching { shared.httpApi()?.rejectQuestion(requestID, workingDirectory()) }
            .onFailure { log.warn("question reject failed: requestID=$requestID", it) }
    }

    internal fun connectProvider(
        providerId: String,
        apiKey: String?,
        models: List<DevEcoHttpApi.ProviderModelInfo> = emptyList(),
    ) {
        val api = requireHttpApi()
        log.debug(
            "connectProvider: providerId=$providerId apiKey=${if (apiKey != null) "(set)" else "null"} models=${models.size} workingDir=${Path.of(workingDirectory()).fileName}",
        )
        api.connectProvider(providerId, apiKey, workingDirectory(), models)
        log.debug("connectProvider: completed successfully for $providerId")
    }

    internal fun addCustomProvider(provider: DevEcoHttpApi.CustomProvider) {
        requireHttpApi().addCustomProvider(provider, workingDirectory())
    }

    internal fun deleteProvider(providerId: String) {
        requireHttpApi().deleteProvider(providerId, workingDirectory())
    }

    internal fun deleteAuthentication(providerId: String) {
        val api = requireHttpApi()
        log.debug("deleteAuthentication: DELETE /auth/$providerId")
        api.deleteAuthentication(providerId)
        log.debug("deleteAuthentication: completed for $providerId")
    }

    internal fun storeApiKey(providerId: String, apiKey: String) {
        requireHttpApi().storeApiKey(providerId, apiKey)
    }

    internal fun deleteProviderModel(providerId: String, modelId: String) {
        requireHttpApi().deleteProviderModel(providerId, modelId, workingDirectory())
    }

    internal fun skillEntries(): List<DevEcoHttpApi.SkillEntry> = shared.httpApi()?.skills(workingDirectory()).orEmpty()

    // Last successful /command fetch for this project. Cached here rather than in a
    // single SessionController so a fresh session can classify its first prompt even
    // before its own asynchronous refresh lands.
    @Volatile
    private var cachedCommands: List<DevEcoHttpApi.CommandEntry> = emptyList()

    internal fun commandEntries(): List<DevEcoHttpApi.CommandEntry> {
        val entries = shared.httpApi()?.commands(workingDirectory()).orEmpty()
        // Keep the last non-empty snapshot: a transient HTTP failure must not wipe
        // the classification used by sends that race with the next refresh.
        if (entries.isNotEmpty()) cachedCommands = entries
        return entries
    }

    internal fun cachedCommandEntries(): List<DevEcoHttpApi.CommandEntry> = cachedCommands

    internal fun setSkillEnabled(name: String, scope: DevEcoHttpApi.SkillScope, enabled: Boolean) {
        requireHttpApi().setSkillEnabled(name, scope, enabled, workingDirectory())
    }

    internal fun sessionDiff(sessionId: String): List<DevEcoHttpApi.FileEditDiff> =
        shared.httpApi()?.sessionDiff(sessionId, workingDirectory()).orEmpty()

    internal fun fileCaptureProtocol(): FileCaptureProtocol {
        val api = shared.httpApi() ?: return FileCaptureProtocol(known = false, reachable = false)
        return runCatching { api.fileCaptureCapabilities(workingDirectory()) }.getOrElse {
            FileCaptureProtocol(known = false, reachable = false)
        }
    }

    internal fun fileCaptures(sessionId: String): List<ExternalFileCapture> =
        requireHttpApi().fileCaptures(sessionId, workingDirectory())

    internal fun fileCaptureVersion(sessionId: String, versionId: String): ByteArray? =
        requireHttpApi().fileCaptureVersion(sessionId, versionId, workingDirectory())

    internal fun cleanupFileCaptureHistory(activeSessionIds: Set<String>, retentionMillis: Long) {
        shared.httpApi()?.cleanupFileCaptureHistory(activeSessionIds, retentionMillis, workingDirectory())
    }

    /** One prompt's diff, used to repair historic turn-card counts. */
    internal fun sessionTurnDiff(sessionId: String, messageId: String): List<DevEcoHttpApi.FileEditDiff> =
        shared.httpApi()?.sessionDiff(
            sessionId,
            workingDirectory(),
            messageId = messageId,
        ).orEmpty()

    /** Counts-only range list: no patch, so the panel never rebuilds every file. */
    internal fun vcsDiffSummary(
        mode: String,
        counts: String? = null,
        commitOid: String? = null,
        sourceOid: String? = null,
        targetOid: String? = null,
    ): DevEcoHttpApi.VcsDiffSummary? =
        shared.httpApi()?.vcsDiffSummary(workingDirectory(), mode, counts, commitOid, sourceOid, targetOid)

    /** Full-context patch for one selected file in the current range. */
    internal fun vcsFileDiff(
        mode: String,
        path: String,
        commitOid: String? = null,
        sourceOid: String? = null,
        targetOid: String? = null,
    ): List<DevEcoHttpApi.FileEditDiff>? =
        shared.httpApi()?.vcsFileDiff(workingDirectory(), mode, path, commitOid, sourceOid, targetOid)

    /** Repository identity for the changes range menu; null on transport failure. */
    internal fun vcsInfo(): DevEcoHttpApi.VcsInfo? = shared.httpApi()?.vcsInfo(workingDirectory())

    /** Commits reachable from HEAD, newest first; the cursor keeps pages on one head. */
    internal fun vcsCommits(limit: Int, cursor: String? = null): DevEcoHttpApi.VcsCommitPage? =
        shared.httpApi()?.vcsCommits(workingDirectory(), limit, cursor)

    internal fun vcsBranches(): DevEcoHttpApi.VcsBranchList? =
        shared.httpApi()?.vcsBranches(workingDirectory())

    internal fun sessionMessagesOrNull(
        sessionId: String,
        limit: Int = 0,
    ): List<DevEcoHttpApi.SessionMessageTime>? =
        shared.httpApi()?.sessionMessages(sessionId, workingDirectory(), limit)

    internal fun sessionMessages(
        sessionId: String,
        limit: Int = 0,
    ): List<DevEcoHttpApi.SessionMessageTime> =
        sessionMessagesOrNull(sessionId, limit).orEmpty()

    // Bounded lookup assumes newest-first pages and a terminal assistant as the turn's final message.
    internal fun exactTerminalAssistant(
        sessionId: String,
        userMessageId: String,
        turnStartedAt: Long,
    ): DevEcoHttpApi.SessionMessageTime? =
        shared.httpApi()
            ?.sessionMessages(
                sessionId,
                workingDirectory(),
                limit = 20,
                timeout = Duration.ofSeconds(2),
            )
            ?.let { latestTerminalAssistantAfter(it, userMessageId, turnStartedAt) }

    internal fun globalSearch(
        query: String,
        kind: String,
        workspaceId: String?,
        limit: Int = 20,
        offset: Int = 0,
    ): GlobalSearchResult =
        requireHttpApi().globalSearch(
            query = query,
            kind = kind,
            workspaceId = workspaceId,
            limit = limit,
            offset = offset,
            directory = workingDirectory(),
        )

    internal fun sessionUsage(messages: List<DevEcoHttpApi.SessionMessageTime>): Pair<Long, Long>? {
        val (used, providerId, modelId) = latestHttpUsage(messages) ?: return null
        val contextLimit = shared.httpApi()?.modelContextLimit(providerId, modelId, workingDirectory()) ?: return null
        return used to contextLimit
    }

    internal fun latestHttpUsage(messages: List<DevEcoHttpApi.SessionMessageTime>): Triple<Long, String, String>? {
        val latestAssistant = messages
            .filter {
                it.role == "assistant" &&
                    it.providerId != null &&
                    it.modelId != null &&
                    it.contextTokens > 0L
            }
            .maxByOrNull { it.completedAt ?: it.createdAt }
            ?: return null
        val providerId = latestAssistant.providerId ?: return null
        val modelId = latestAssistant.modelId ?: return null
        return Triple(latestAssistant.contextTokens, providerId, modelId)
    }

    internal fun lastAssistantCreditError(sessionId: String, expectedParentId: String? = null): Pair<String, String>? =
        shared.httpApi()?.lastAssistantCreditError(sessionId, workingDirectory(), expectedParentId)

    internal fun sessionSuggestions(
        sessionId: String,
        model: String?,
        userMessageId: String,
        assistantMessageIds: List<String>,
    ): List<String> {
        val api = shared.httpApi() ?: return emptyList()
        return runCatching { api.sessionSuggestions(sessionId, workingDirectory(), model, userMessageId, assistantMessageIds) }
            .onFailure { log.warn("Failed to fetch next-turn suggestions for $sessionId, model=${model ?: "<default>"}", it) }
            .getOrDefault(emptyList())
    }

    internal fun deleteMessage(sessionId: String, messageId: String): Boolean =
        shared.httpApi()?.deleteMessage(sessionId, messageId, workingDirectory()) ?: false

    internal fun sessionTranscript(sessionId: String): DevEcoHttpApi.TranscriptResult =
        requireHttpApi().sessionTranscript(sessionId, workingDirectory())

    /** Stops a (sub)session; see [DevEcoHttpApi.abortSession] for why not ACP cancel. */
    internal fun abortSession(sessionId: String) {
        requireHttpApi().abortSession(sessionId, workingDirectory())
    }

    internal fun sessionChildren(parentId: String): List<DevEcoHttpApi.ChildSessionInfo> =
        requireHttpApi().sessionChildren(parentId, workingDirectory())

    internal fun revertMessage(
        sessionId: String,
        messageId: String,
        skipFiles: Boolean = false,
        checkConflicts: Boolean = false,
    ): DevEcoHttpApi.RevertResult =
        requireHttpApi().revertMessage(
            sessionId = sessionId,
            messageId = messageId,
            directory = workingDirectory(),
            skipFiles = skipFiles,
            checkConflicts = checkConflicts,
        )

    internal fun unrevertSession(sessionId: String) {
        requireHttpApi().unrevertSession(sessionId, workingDirectory())
    }

    /**
     * This project is attached to the shared backend AND its connection is
     * alive. Attachment is what routes stream events (session.status,
     * config.updated, resync) to this project: with several open projects
     * sharing one backend the connection is alive as soon as the FIRST
     * project connects, so testing the connection alone short-circuits every
     * later project's connect() call sites — the project stays functional
     * (sessions route on demand) but blind to stream events.
     */
    fun isConnected(): Boolean = attachment != null && shared.isConnected()

    /** Migration support: working directory string for source detection. */
    internal fun migrationWorkingDirectory(): String = workingDirectory()

    /** Migration support: backend-reported paths (config/projectConfig/worktree). */
    internal fun migrationPaths(): DevEcoHttpApi.CodePaths? = shared.httpApi()?.paths(workingDirectory())

    /** Migration support: HTTP façade; throws when the backend is unavailable. */
    internal fun migrationHttpApi(): DevEcoHttpApi = requireHttpApi()

    internal fun skillPaths(): DevEcoHttpApi.CodePaths? = shared.httpApi()?.paths(workingDirectory())

    internal fun refreshInstance() {
        val api = requireHttpApi()
        cachedCommands = emptyList()
        log.debug("refreshInstance: disposing instance for ${Path.of(workingDirectory()).fileName}")
        api.disposeInstance(workingDirectory())
        // Invalidate the ACP client's session config cache so the next
        // loadSession call fetches fresh configOptions from the backend.
        requireClient().invalidateSessionCache()
        log.info("refreshInstance: completed")
    }

    // Light alternative to refreshInstance for config-only changes
    // (provider/model edits, skill import): refreshes the backend's
    // config-derived caches without disposing the instance, so in-flight
    // sessions keep running. Reserved full-dispose flows (migration) still
    // use refreshInstance().
    internal fun refreshInstanceConfig() {
        val api = requireHttpApi()
        log.debug("refreshInstanceConfig: refreshing config caches for ${Path.of(workingDirectory()).fileName}")
        api.refreshConfig(workingDirectory())
        // Invalidate the ACP client's session config cache so the next
        // loadSession call fetches fresh configOptions from the backend.
        requireClient().invalidateSessionCache()
        log.info("refreshInstanceConfig: completed")
    }

    internal fun mcpMarketplaceList(page: Int, pageSize: Int, keyword: String?): MatrixMcpMarketplace.Page =
        MatrixMcpMarketplace.list(page, pageSize, keyword)

    internal fun mcpMarketplaceDetails(id: String): MatrixMcpMarketplace.Item = MatrixMcpMarketplace.details(id)

    internal fun addMarketplaceMcp(marketplaceId: String): String {
        val item = MatrixMcpMarketplace.details(marketplaceId)
        val installed = MatrixMcpMarketplace.configuration(item)
        addMcpServer(installed.name, installed.config)
        return installed.name
    }

    internal fun addSessionListener(listener: (AcpSessionUpdate) -> Unit) {
        sessionListeners.add(listener)
    }

    internal fun removeSessionListener(listener: (AcpSessionUpdate) -> Unit) {
        sessionListeners.remove(listener)
    }

    internal fun addQueuePositionListener(listener: (String, SessionStatusInfo) -> Unit) {
        queuePositionListeners.add(listener)
    }

    internal fun removeQueuePositionListener(listener: (String, SessionStatusInfo) -> Unit) {
        queuePositionListeners.remove(listener)
    }

    internal fun publishSessionStatus(sessionId: String, status: SessionStatusInfo) {
        for (listener in queuePositionListeners) {
            try {
                listener(sessionId, status)
            } catch (e: RuntimeException) {
                log.warn("Session status listener failed", e)
            }
        }
    }

    fun addPermissionHandler(handler: suspend (RequestPermissionRequest) -> RequestPermissionResponse?) {
        permissionHandlers.add(handler)
    }

    fun removePermissionHandler(handler: suspend (RequestPermissionRequest) -> RequestPermissionResponse?) {
        permissionHandlers.remove(handler)
    }

    // replay=true re-sends session/load even when the connection has the session cached,
    // because the backend replays the full history on every load — callers whose message
    // list is empty (a re-opened editor tab) depend on that replay for their content.
    fun loadSession(sessionId: String, replay: Boolean = false, sideChat: Boolean = false): List<SessionConfigOption> =
        shared.loadSessionFor(this, sessionId, workingDirectory(), { ideMcpSession.acquire() }, replay, sideChat)

    internal fun getAvailableCommands(sessionId: String): List<org.deveco.code.session.model.command.CommandChoice> =
        requireClient().getAvailableCommands(sessionId)
            .map {
                org.deveco.code.session.model.command.CommandChoice(
                    it.first,
                    it.second,
                    org.deveco.code.session.model.command.CommandKindInference.infer(it.first, it.third),
                    it.third,
                )
            }

    internal fun getCachedUsage(sessionId: String): Pair<Long, Long>? = requireClient().getCachedUsage(sessionId)

    fun unloadSession(sessionId: String) {
        shared.closeSessionIfLive(sessionId)
    }

    private val newSessionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun newSession(): String {
        val start = System.currentTimeMillis()
        val id = shared.newSessionFor(this, workingDirectory()) { ideMcpSession.acquire() }
        newSessionIds.add(id)
        log.info("newSession: created $id in ${System.currentTimeMillis() - start}ms")
        return id
    }

    /** HTTP fork never starts an ACP load, so no historical replay is left without a receiver. */
    fun forkSession(
        sourceSessionId: String,
        messageID: String? = null,
        sideChat: Boolean = true,
    ): Pair<String, Int?> {
        val api = requireHttpApi()
        val forked = api.forkSession(sourceSessionId, workingDirectory(), messageID, sideChat)
        return forked.id to forked.inheritedMessages
    }

    internal fun sessionHasRevert(sessionId: String): Boolean? =
        runCatching { shared.httpApi()?.sessionHasRevert(sessionId, workingDirectory()) }.getOrNull()

    internal fun sideChatInheritedMessages(sessionId: String): Int? =
        shared.httpApi()?.sideChatInheritedMessages(sessionId, workingDirectory())
    fun isNewSession(sessionId: String): Boolean = newSessionIds.remove(sessionId)

    fun deleteSession(sessionId: String) {
        val api = requireHttpApi()

        try {
            shared.closeSession(sessionId)
            if (!api.deleteSession(sessionId, workingDirectory())) {
                throw IllegalStateException("DevEco did not delete session $sessionId")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Session deletion was interrupted", e)
        } catch (e: IOException) {
            throw IllegalStateException("Failed to call OpenCode HTTP API", e)
        }
    }

    /** Sends a prompt and reports the terminal ACP outcome as a domain result; never blocks. */
    internal fun prompt(
        sessionId: String,
        text: String,
        notifyOutcome: Boolean = true,
        onUserId: (String?) -> Unit = {},
        onDone: (ActivityResult) -> Unit,
        messageId: String? = null,
    ) {
        promptTracked(sessionId, onDone, notifyOutcome) { connection, done ->
            connection.prompt(sessionId, text, onUserId, done, messageId)
        }
    }

    /** Overload of [prompt] for prompts with prebuilt content blocks (attachments). */
    internal fun prompt(
        sessionId: String,
        blocks: List<ContentBlock>,
        notifyOutcome: Boolean = true,
        onUserId: (String?) -> Unit = {},
        onDone: (ActivityResult) -> Unit,
        messageId: String? = null,
    ) {
        promptTracked(sessionId, onDone, notifyOutcome) { connection, done ->
            connection.prompt(sessionId, blocks, onUserId, done, messageId)
        }
    }

    internal fun steerPrompt(
        sessionId: String,
        prompt: Prompt,
        messageId: String,
        agent: String?,
        providerId: String?,
        modelId: String?,
        variant: String?,
    ) {
        requireHttpApi().steerSession(
            sessionId = sessionId,
            directory = workingDirectory(),
            messageId = messageId,
            parts = prompt.toHttpPromptParts(),
            agent = agent,
            providerId = providerId,
            modelId = modelId,
            variant = variant,
        )
    }

    private fun promptTracked(
        sessionId: String,
        onDone: (ActivityResult) -> Unit,
        notifyOutcome: Boolean,
        invoke: (AcpClientConnection, (Throwable?, StopReason?) -> Unit) -> Unit,
    ) {
        // Backend-down failures are reported through onDone (callers are on
        // the EDT) and still tracked, so the session is marked abnormal.
        val connection = try {
            requireClient()
        } catch (e: Throwable) {
            trackPrompt(sessionId, onDone, notifyOutcome) { done -> done(e, null) }
            return
        }
        // First conversation of this project: the one-shot legacy skill migration
        // settles first (bounded, fail-open, off the caller thread — EDT callers).
        if (!skillMigrationGatePassed) {
            if (!ProjectSkillMigration.isSettled(project)) {
                skillMigrationGatePassed = true
                trackPrompt(sessionId, onDone, notifyOutcome) { done ->
                    ApplicationManager.getApplication().executeOnPooledThread {
                        ProjectSkillMigration.awaitBeforePrompt(project)
                        dispatchPrompt(connection, sessionId, invoke, done)
                    }
                }
                return
            }
            skillMigrationGatePassed = true
        }
        trackPrompt(sessionId, onDone, notifyOutcome) { done ->
            dispatchPrompt(connection, sessionId, invoke, done)
        }
    }

    /** Dispatches the prompt RPC; re-loads the session first when a backend restart emptied it. */
    private fun dispatchPrompt(
        connection: AcpClientConnection,
        sessionId: String,
        invoke: (AcpClientConnection, (Throwable?, StopReason?) -> Unit) -> Unit,
        done: (Throwable?, StopReason?) -> Unit,
    ) {
        if (connection.isSessionLoaded(sessionId)) {
            invoke(connection, done)
            return
        }
        // A backend restart (last project closed killed the shared process,
        // or a reconnect) leaves the fresh connection's session map empty
        // while the UI still holds the durable session. Re-load before
        // prompting; loadSession is a blocking RPC, so keep it off the EDT.
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                loadSession(sessionId)
                invoke(requireClient(), done)
            } catch (e: Throwable) {
                done(e, null)
            }
        }
    }

    private fun trackPrompt(
        sessionId: String,
        onDone: (ActivityResult) -> Unit,
        notifyOutcome: Boolean,
        invoke: ((Throwable?, StopReason?) -> Unit) -> Unit,
    ) {
        sessionStatusTracker.markRunning(sessionId)
        invoke { error, stopReason ->
            sessionStatusTracker.markDone(sessionId)
            val duration = sessionStatusTracker.lastDuration(sessionId)
            duration?.let { SessionStorage.saveLastDuration(project, sessionId, it) }
            val sessionClosed =
                error != null &&
                    error !is CancellationException &&
                    isSessionClosed(sessionId)
            val result = promptActivityResult(
                error = error,
                stopReason = stopReason,
                sessionClosed = sessionClosed,
            )
            val healthy = result is ActivityResult.Completed || result is ActivityResult.Incomplete
            val failed = result is ActivityResult.Failed
            log.info("prompt: done for $sessionId, duration=${duration}ms, result=$result")
            // A healthy round (Completed/Incomplete) recovers a previously-abnormal session so it
            // no longer shows the abnormal state/icon. A failed round marks it abnormal. A
            // cancelled round (user stop or StopReason.CANCELLED) is neither — leave the prior
            // state unchanged.
            when {
                healthy -> {
                    SessionStorage.clearAbnormal(project, sessionId)
                    publishAbnormalChanged(sessionId)
                }

                failed -> {
                    SessionStorage.markAbnormal(project, sessionId)
                    publishAbnormalChanged(sessionId)
                }
            }
            when {
                error == null || error is CancellationException -> Unit
                sessionClosed -> log.warn(
                    "Prompt failed after session was closed by the user, sessionId=$sessionId",
                    error,
                )

                else -> log.warn("Failed to send prompt, sessionId=$sessionId", error)
            }
            // Maintenance prompts (/compact) must not raise a desktop notification.
            // sessionClosed rounds are skipped: upstream reports them as Completed,
            // but the session they would open no longer exists.
            if (notifyOutcome && !sessionClosed) {
                for (listener in promptOutcomeListeners) {
                    try {
                        listener(sessionId, result)
                    } catch (e: RuntimeException) {
                        log.warn("Prompt outcome listener failed", e)
                    }
                }
            }
            onDone(result)
        }
    }

    fun setSessionConfigOption(sessionId: String, configId: String, value: String): List<SessionConfigOption> =
        requireClient().setConfigOption(sessionId, configId, value)

    fun setSessionMode(sessionId: String, modeId: String) = requireClient().setMode(sessionId, modeId)

    private fun requireClient(): AcpClientConnection = shared.requireConnection()

    private fun requireHttpApi(): DevEcoHttpApi =
        shared.httpApi() ?: throw IllegalStateException("DevEco Code HTTP server is not available")

    private fun workingDirectory(): String = project.basePath?.let { java.nio.file.Path.of(it).toString() }
        ?: throw IllegalStateException("The project has no working directory")

    /** Learned at dispatch: the status stream identifies children, not roots. */
    internal fun noteSubagentDispatch(parentSessionId: String, childSessionId: String) {
        childParents[childSessionId] = parentSessionId
    }

    /** Driven by the backend's session.updated event stream; see [SharedAcpBackend]. */
    internal fun onSessionTitleEvent(sessionId: String, title: String) {
        publishSessionTitle(sessionId, title)
    }

    private fun publishSessionTitle(sessionId: String, title: String) {
        if (!SessionTitlePolicy.isUntitled(title)) {
            liveSessionTitles[sessionId] = title
            provisionalSessionTitles.remove(sessionId)
        }
        for (listener in sessionTitleListeners) {
            try {
                listener(sessionId, title)
            } catch (e: RuntimeException) {
                log.warn("Session title listener failed", e)
            }
        }
    }

    /** Driven by the backend's session.status stream; see [SharedAcpBackend]. */
    internal fun onSessionStatusEvent(sessionId: String, status: SessionStatusInfo) {
        val active = status.type != "idle"
        val parent = childParents[sessionId]
        if (parent == null && !rootOnlySessions.contains(sessionId)) {
            // Dispatched while no tab was open, or from another client: routing
            // needs the parent edge, and the probe is HTTP — async, so this
            // event cannot use its result. Drop it; the probe's busy-set repair
            // re-derives whatever it carried.
            resyncSubagents()
            return
        }
        if (parent == null) {
            // Root session: surface retry/busy/idle transitions to the notice bar.
            publishSessionStatus(sessionId, status)
            // A root executing a server-side turn no client RPC tracks, i.e. the
            // re-prompt a background completion notice triggers; our own turns
            // are already covered by the prompt tracker.
            if (!sessionStatusTracker.isPromptInFlight(sessionId)) {
                val wasServerTurn = sessionStatusTracker.hasServerTurn(sessionId)
                sessionStatusTracker.setServerTurn(sessionId, active)
                if (!active && wasServerTurn) {
                    for (listener in serverTurnDoneListeners) {
                        try {
                            listener(sessionId)
                        } catch (e: RuntimeException) {
                            log.warn("Server turn listener failed", e)
                        }
                    }
                }
            }
            return
        }
        if (active) {
            busyChildren.add(sessionId)
            settledChildren.remove(sessionId)
            deferredSettles.remove(sessionId)
            sessionStatusTracker.setSubagentRunning(rootOf(sessionId), true)
            return
        }
        settleChild(sessionId)
    }

    /**
     * Driven by the backend's config.updated stream event (see
     * [SharedAcpBackend]): config-derived data (provider, model, auth, skill)
     * changed for this project's directory — from this IDE or any other
     * client. Reuses the SESSION_REFRESH_TOPIC refresh, which now runs even
     * mid-prompt: set_config_option is adapter-local state and the dropdown
     * update is serialized on the EDT, so the user sees the new model
     * immediately while the current turn keeps running on the model it
     * started with. The backend's caches are already refreshed; this only
     * refreshes IDE-side UI state.
     */
    internal fun onConfigUpdatedEvent() {
        log.info("onConfigUpdatedEvent: refreshing UI state for ${project.name}")
        ApplicationManager.getApplication().invokeLater {
            project.messageBus.syncPublisher(SESSION_REFRESH_TOPIC).onSessionsChanged()
        }
    }

    /** Driven by the backend's vcs.updated event stream; refreshes visible changes views. */
    internal fun onVcsUpdatedEvent() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            for (listener in vcsUpdatedListeners) {
                try {
                    listener()
                } catch (e: RuntimeException) {
                    log.warn("VCS update listener failed", e)
                }
            }
        }
    }

    /** Driven by the backend's vcs.index.updated event stream. */
    internal fun onVcsIndexUpdatedEvent() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            for (listener in vcsIndexUpdatedListeners) {
                try {
                    listener()
                } catch (e: RuntimeException) {
                    log.warn("VCS index update listener failed", e)
                }
            }
        }
    }

    /** The root session a child belongs to; subagents can nest. */
    private fun rootOf(sessionId: String): String {
        var current = sessionId
        var hop = 0
        while (hop++ < 10) {
            val parent = childParents[current] ?: return current
            current = parent
        }
        return current
    }

    /** Idempotent per busy→idle episode: the idle event and a resync repair overlap. */
    private fun settleChild(childSessionId: String) {
        if (!settledChildren.add(childSessionId)) return
        busyChildren.remove(childSessionId)
        // A child whose descendants still run is not finished: settling now would
        // merge a partial result into its card. The last descendant's settle
        // drains it.
        if (hasBusyDescendant(childSessionId)) {
            deferredSettles.add(childSessionId)
            return
        }
        finishSettle(childSessionId)
        drainDeferredSettles()
    }

    private fun finishSettle(childSessionId: String) {
        val root = rootOf(childSessionId)
        if (busyChildren.none { rootOf(it) == root }) sessionStatusTracker.setSubagentRunning(root, false)
        // The final-state read is blocking HTTP: keep it off the status worker
        // so one slow child cannot delay other sessions' events.
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val probe = shared.httpApi()?.sessionFinalAssistant(childSessionId, workingDirectory())
            // A resumed task reuses the jobId and re-busies this same child;
            // merging the stale outcome would kill the new run's card.
            if (childSessionId in busyChildren) return@executeOnPooledThread
            dispatchSettledOutcome(childSessionId, probe)
        }
    }

    private fun drainDeferredSettles() {
        val ready = deferredSettles.filterNot { hasBusyDescendant(it) }
        deferredSettles.removeAll(ready.toSet())
        ready.forEach { finishSettle(it) }
    }

    /** True while any known child below [sessionId] is still busy. */
    private fun hasBusyDescendant(sessionId: String): Boolean =
        busyChildren.any { hasAncestor(it, sessionId) }

    private fun hasAncestor(candidate: String, ancestor: String): Boolean {
        var current = candidate
        var hop = 0
        while (hop++ < 10) {
            val parent = childParents[current] ?: return false
            if (parent == ancestor) return true
            current = parent
        }
        return false
    }

    /**
     * Settles a final-state probe into the registered handlers — the single
     * choke point both the live busy→idle settle and the reconcile repair flow
     * through, so the two can never disagree on defaulting again. Only a
     * [DevEcoHttpApi.SubagentProbeOutcome.Finalized] state may fold a card:
     * NotFinalized (finalization lag, or a turn frozen by a lost backend) and
     * ProbeFailed (one flaky read) also occur while the child is alive, and
     * the fold locks the card against later corrections. An unfinalized card
     * waits for the real settle or the next reconcile trigger instead.
     */
    private fun dispatchSettledOutcome(childSessionId: String, probe: DevEcoHttpApi.SubagentProbeOutcome?) {
        if (probe !is DevEcoHttpApi.SubagentProbeOutcome.Finalized) return
        for (handler in backgroundSettledHandlers) handler(childSessionId, probe.state, probe.body)
    }

    /**
     * Replay-time repair for stale task cards: the backend defers a settled
     * task's completion notice to the next user prompt after an abort, and a
     * backend lost across an IDE restart freezes a running foreground part
     * forever — both leave the card spinning. Covers background cards (matched
     * by job wrapper) and foreground cards (matched by child session link).
     * Children the backend still reports busy keep running (the status stream
     * settles them); the rest get one final-state read, and only a finalized
     * outcome settles — a probe failure or an unfinalized message never folds.
     */
    fun reconcileBackgroundCards(childSessionIds: Set<String>) {
        if (project.isDisposed || childSessionIds.isEmpty()) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val busy = runCatching { shared.httpApi()?.sessionsWithBusySubagents(workingDirectory())?.busy }
                .onFailure { log.debug("Background subagent resync failed", it) }
                .getOrNull() ?: return@executeOnPooledThread
            for (child in childSessionIds) {
                if (child in busy) continue
                val probe = shared.httpApi()?.sessionFinalAssistant(child, workingDirectory())
                // A resumed task re-busies the child while the read is in flight.
                if (child in busyChildren) continue
                dispatchSettledOutcome(child, probe)
            }
        }
    }

    // One probe in the air at a time; concurrent triggers coalesce into it.
    private val resyncInFlight = AtomicBoolean(false)

    /**
     * Reconciles after (re)connecting and on first sight of an unknown session.
     * The probe is HTTP: it runs on a pooled thread — a slow one must not
     * head-of-line block the ordered status worker — and its result is applied
     * back on the worker, ordered with live events.
     */
    internal fun resyncSubagents() {
        if (project.isDisposed || !resyncInFlight.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val probe = runCatching { shared.httpApi()?.sessionsWithBusySubagents(workingDirectory()) }
                    .onFailure { log.debug("Background subagent resync failed", it) }
                    .getOrNull()
                shared.postStatusTask { applyResync(probe) }
            } finally {
                resyncInFlight.set(false)
            }
        }
    }

    /** Runs on the status worker; [probe] is null when the probe itself failed. */
    private fun applyResync(probe: DevEcoHttpApi.SubagentProbe?) {
        if (probe == null) return
        childParents.putAll(probe.parents)
        val reabsorbed = probe.busy.filter { probe.parents.containsKey(it) }
        busyChildren.addAll(reabsorbed)
        // A reabsorbed child may carry settled/deferred marks from an earlier
        // episode (its busy event was lost across the stream gap); mirror the
        // busy branch so its next idle can settle it instead of spinning.
        reabsorbed.forEach {
            settledChildren.remove(it)
            deferredSettles.remove(it)
        }
        // A truncated page list makes the busy set incomplete: the additive
        // learning above is safe, but repairs keyed on "absent means finished"
        // would stop sessions that are simply beyond the last page.
        if (probe.truncated) return
        // Roots stay in rootOnlySessions for good, so each session is probed at
        // most once; an idle session is absent from the busy-only probe by
        // design, and clearing would unlearn every not-currently-busy root.
        rootOnlySessions.addAll(probe.busy.filter { !probe.parents.containsKey(it) })
        // Children that went idle while no event reached us (stream gap, or a
        // resync landing between their busy and idle event) still owe a settle.
        val vanished = busyChildren - probe.busy
        busyChildren.retainAll(probe.busy)
        for (id in vanished) settleChild(id)
        // Repair the aggregate running state the stream may have missed.
        for (id in sessionStatusTracker.subagentSnapshot() + probe.roots) {
            sessionStatusTracker.setSubagentRunning(id, id in probe.roots)
        }
        for (id in sessionStatusTracker.serverTurnSnapshot()) {
            if (id !in probe.busy) sessionStatusTracker.setServerTurn(id, false)
        }
        for (id in probe.busy) {
            if (id in probe.parents || sessionStatusTracker.isPromptInFlight(id)) continue
            sessionStatusTracker.setServerTurn(id, true)
        }
    }

    /** Sidebar aggregate: sessions running beyond a client prompt. */
    fun extraRunningIds(): Set<String> = sessionStatusTracker.extraRunningIds()

    /** True while a server-side turn (a background notice re-prompt) runs for the session. */
    fun hasServerTurn(sessionId: String): Boolean = sessionStatusTracker.hasServerTurn(sessionId)

    /** The project this facade belongs to; the shared backend uses it for routing. */
    internal val owningProject: Project
        get() = project

    /**
     * Null-safe [workingDirectory] for routing stream events. Canonicalized once:
     * the backend reports realpath'd directories (/tmp as /private/tmp on macOS),
     * so raw string equality would miss symlinked project prefixes.
     */
    internal val projectDirectory: String?
        get() = canonicalDirectory ?: project.basePath?.let {
            runCatching { java.io.File(it).canonicalPath }.getOrDefault(it)
        }?.also { canonicalDirectory = it }

    @Volatile
    private var canonicalDirectory: String? = null

    internal fun publishSessionUpdate(notification: AcpSessionUpdate) {
        for (listener in sessionListeners) {
            try {
                listener(notification)
            } catch (e: RuntimeException) {
                log.warn("Session update listener failed", e)
            }
        }
    }

    internal suspend fun requestPermission(request: RequestPermissionRequest): RequestPermissionResponse {
        for (handler in permissionHandlers) {
            val response = handler(request)
            if (response != null) return response
        }
        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
    }

    internal suspend fun requestElicitation(request: ElicitationRequest): ElicitationResponse {
        for (handler in elicitationHandlers) {
            val response = handler(request)
            if (response != null) return response
        }
        return ElicitationResponse(answers = emptyMap(), accepted = false)
    }

    internal fun addElicitationHandler(handler: suspend (ElicitationRequest) -> ElicitationResponse?) {
        elicitationHandlers.add(handler)
    }

    internal fun removeElicitationHandler(handler: suspend (ElicitationRequest) -> ElicitationResponse?) {
        elicitationHandlers.remove(handler)
    }

    internal fun registerQuestionCompleter(sessionId: String, completer: (List<List<String>>?) -> Unit): () -> Unit =
        shared.registerQuestionCompleter(sessionId, completer)

    internal fun completeQuestion(sessionId: String, answers: List<List<String>>?): Boolean =
        shared.completeQuestion(sessionId, answers)

    override fun dispose() {
        // Children (attachment, IDE MCP session) are disposed by the tree first.
    }
}

/**
 * Headless-testable core of [AcpClientService.runningConversationCount]: a
 * session in both sets (e.g. a root with a prompt in flight and a background
 * subagent) counts once.
 */
internal fun runningSessionsCount(runningKeys: Collection<String>, extraRunning: Set<String>): Int =
    (runningKeys + extraRunning).toSet().size
