package org.deveco.code.session.replay

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.SessionContext
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.command.SessionCommands
import org.deveco.code.session.configuration.SessionOptions
import org.deveco.code.session.model.ChatSession
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.SnapshotPlan
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.planSessionSnapshot
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptAudience
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.toFileReferences
import org.deveco.code.session.model.prompt.withTextAudience

@OptIn(UnstableApi::class)
internal class ConversationLoader(
    private val context: SessionContext,
    private val replay: ConversationReplay,
    private val applySnapshotUi: (SnapshotPlan) -> Unit,
    private val resetActiveStreamIds: () -> Unit,
    private val log: Logger,
    private val enqueueSessionUiUpdate: (() -> Unit) -> Unit,
    private val isDisposed: () -> Boolean,
    private val resetTurnState: () -> Unit,
    private val resetActiveMessage: () -> Unit,
    private val consumeOnLoaded: () -> (() -> Unit)?,
    private val consumeOnReady: () -> (() -> Unit)?,
    private val consumeAutoSendOnReady: () -> String?,
    private val sendPrompt: (String) -> Boolean,
    private val restoreCommands: () -> Unit,
    private val markLoadSucceeded: () -> Unit,
    private val restoreEditedFiles: () -> Unit,
    private val onLoadFinished: (Boolean) -> Unit,
    private val applyUsage: (Triple<Long, Long, Long>) -> Unit,
    private val reportLoadFailure: (Exception) -> Unit,
    private val reconcileBackgroundCards: () -> Unit,
    private val restoreSkillExpansion: (String) -> String?,
    private val mergeBackgroundNotification: (String) -> Unit,
    private val inheritedMessages: () -> Int? = { null },
    private val isSideChat: () -> Boolean = { false },
) {
    private val chatSession get() = context.chatSession
    private val service get() = context.acp
    private val project get() = context.project
    private val sessionOptions get() = context.sessionOptions
    private val sessionCommands get() = context.sessionCommands
    private val conversation get() = chatSession.conversation

    @Volatile
    private var serverMessageCache: List<DevEcoHttpApi.SessionMessageTime> = emptyList()
    private val anonymousUserReplay = AnonymousUserReplay()
    private val snapshotCoordinator = SnapshotRefreshCoordinator()

    fun loadSession() {
        loadFromBackend()
        consumeOnLoaded()?.invoke()
        restoreCommands()
    }

    fun handleUserMessage(update: SessionUpdate.UserMessageChunk) {
        resetActiveMessage()
        val messageId = update.messageId?.value
        val part = AcpUserPromptMapper.toPromptPart(update.content, null) ?: return
        val textPart = part as? PromptPart.Text
        val messageInternalOnly = textPart?.audience == PromptAudience.ASSISTANT
        if (chatSession.prompting && !messageInternalOnly) return
        SessionStorage.markInteracted(project, chatSession.id)
        anonymousUserReplay.endRun(messageId, messageInternalOnly, textPart != null)
        if (textPart != null) {
            val existingId = anonymousUserReplay.extendTarget(messageId, messageInternalOnly)
            val existing = existingId
                ?.let { conversation.message(it) as? ConversationItem.User }
            if (existing != null) {
                conversation.replaceMessageAt(existing.id, existing.withAppendedText(textPart.text))
                return
            }
        }
        val replayed = replay.acceptContent(messageId, part) ?: return
        val internalOnly = !replayed.input.prompt.hasUserVisibleContent
        val index = if (textPart != null) {
            replay.acceptTextIndex(messageId, internalOnly).first
        } else {
            replay.userIndex(messageId) ?: replay.acceptNonTextIndex(messageId) ?: -1
        }
        val (originalText, fileRefs, attachments) = replay.decorations(index)
        val serverText = replayed.input.prompt.text
        val restoredSkillText = restoreSkillExpansion(serverText)
        val typedText = originalText
            ?: restoredSkillText
            ?: serverText
        val item = appendUserMessage(
            baseInput = replayed.input,
            typedText = typedText,
            expandedTextSnapshot = serverText.takeIf {
                originalText == null && restoredSkillText == null && it.isNotBlank() && it != typedText
            },
            attachments = attachments,
            fileRefs = fileRefs,
            pluginCachedDisplayText = originalText,
            internalOnly = internalOnly,
            sourceMessageId = messageId,
        )
        if (messageId == null && !internalOnly) anonymousUserReplay.started(item.id)
        if (internalOnly && serverText.isNotBlank()) {
            mergeBackgroundNotification(serverText)
        }
    }

    private fun appendUserMessage(
        baseInput: ConversationInput?,
        typedText: String,
        expandedTextSnapshot: String?,
        attachments: List<PromptPart>,
        fileRefs: List<FileReference>,
        pluginCachedDisplayText: String?,
        internalOnly: Boolean,
        sourceMessageId: String?,
    ): ConversationItem.User {
        val replayContext = selectReplayContext(
            serverPrompt = baseInput?.prompt,
            cachedAttachments = attachments,
            cachedFileReferences = fileRefs,
        )
        val prompt = PromptDraft().apply {
            this.text = typedText
            replayContext.attachments.forEach(::addContextPart)
            replayContext.fileReferences.forEach(::addFileReference)
            val leadingPart = replayContext.attachments.firstOrNull()
                ?: replayContext.fileReferences.firstOrNull()
                ?: baseInput?.prompt?.userVisibleParts?.firstOrNull()
            if (leadingPart != null && leadingPart !is PromptPart.Text) {
                putTextAfterContext()
            }
        }.snapshot(expandedTextSnapshot = expandedTextSnapshot)
            .let { if (internalOnly) it.withTextAudience(PromptAudience.ASSISTANT) else it }
        val input = (
            baseInput ?: ConversationInput.fromPrompt(
                id = sourceMessageId ?: "USER-${System.nanoTime()}",
                prompt = prompt,
                createdAt = System.currentTimeMillis(),
            )
            ).copy(
            prompt = prompt,
        )
        return conversation.upsertUser(
            input = input,
            internalOnly = internalOnly,
            sourceMessageId = sourceMessageId,
            pluginCachedDisplayText = pluginCachedDisplayText,
        )
    }

    fun resetAnonymousUserReplay() {
        anonymousUserReplay.reset()
    }

    fun onConversationCleared() {
        replay.markIncomplete()
        anonymousUserReplay.reset()
        snapshotCoordinator.advanceEpoch()
        snapshotCoordinator.forgetApplied()
    }

    /** A prompt or load starts a new transcript lifecycle; older snapshots may no longer commit. */
    fun advanceSnapshotEpoch() {
        snapshotCoordinator.advanceEpoch()
    }

    /** A mutation changed the durable transcript outside the normal turn lifecycle. */
    fun invalidateSnapshots() {
        snapshotCoordinator.advanceEpoch()
        snapshotCoordinator.forgetApplied()
    }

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
    fun refreshSnapshot(reason: String, prefetched: List<DevEcoHttpApi.SessionMessageTime>? = null) {
        val request = snapshotCoordinator.begin(context.sessionId)
        if (request == null) {
            log.debug("Coalescing session snapshot refresh ($reason): another refresh is in flight")
            return
        }
        val dirtyToken = chatSession.snapshotDirtyToken()
        ApplicationManager.getApplication().executeOnPooledThread {
            val snapshot = prefetched
                ?: runCatching { service.sessionMessages(request.sessionId) }
                    .onFailure { log.debug("Session snapshot refresh failed ($reason)", it) }
                    .getOrNull()
            if (snapshot == null) {
                finishSnapshot(request, reason)
                return@executeOnPooledThread
            }
            val visibleSnapshot = snapshot.drop(inheritedMessages() ?: 0)
            if (visibleSnapshot.isEmpty() && !isSideChat()) {
                finishSnapshot(request, reason)
                return@executeOnPooledThread
            }
            val signature = SnapshotRefreshCoordinator.Signature(
                sessionId = request.sessionId,
                messageCount = visibleSnapshot.size,
                hash = visibleSnapshot.hashCode(),
            )
            if (snapshotCoordinator.isApplied(signature)) {
                log.debug(
                    "Skipping unchanged durable session snapshot ($reason): " +
                        "messages=${visibleSnapshot.size}, sessionId=${request.sessionId}",
                )
                finishSnapshot(request, reason)
                return@executeOnPooledThread
            }
            enqueueSessionUiUpdate {
                captureSnapshot(request, reason, snapshot, visibleSnapshot, signature, dirtyToken)
            }
        }
    }

    private fun captureSnapshot(
        request: SnapshotRefreshCoordinator.Request,
        reason: String,
        snapshot: List<DevEcoHttpApi.SessionMessageTime>,
        visibleSnapshot: List<DevEcoHttpApi.SessionMessageTime>,
        signature: SnapshotRefreshCoordinator.Signature,
        dirtyToken: Long,
    ) {
        if (snapshotCoordinator.isStale(request, context.sessionId, isDisposed())) {
            finishSnapshot(request, reason)
            return
        }
        // Only the mutable transcript is read on the EDT; projection runs pooled.
        val hiddenSourceIds = snapshot
            .take(inheritedMessages() ?: 0)
            .mapTo(mutableSetOf()) { it.id }
        val previousItems = conversation.items().filterNot { item ->
            conversation.sourceMessageId(item.id) in hiddenSourceIds
        }
        val previousIds = previousItems.mapTo(mutableSetOf()) { it.id }
        val previousOrigins = conversation.sourceOrigins().filterKeys { it in previousIds }
        ApplicationManager.getApplication().executeOnPooledThread {
            val plan = runCatching {
                planSessionSnapshot(
                    snapshot = visibleSnapshot,
                    previousItems = previousItems,
                    originalTexts = replay.originalTexts,
                    fileReferences = replay.fileReferences,
                    attachments = replay.attachments,
                    restoreTypedText = restoreSkillExpansion,
                    previousOrigins = previousOrigins,
                )
            }.onFailure { log.warn("Session snapshot projection failed ($reason)", it) }
                .getOrNull()
            if (plan == null) {
                finishSnapshot(request, reason)
                return@executeOnPooledThread
            }
            enqueueSessionUiUpdate {
                commitSnapshot(request, reason, visibleSnapshot, signature, dirtyToken, plan)
            }
        }
    }

    private fun commitSnapshot(
        request: SnapshotRefreshCoordinator.Request,
        reason: String,
        snapshot: List<DevEcoHttpApi.SessionMessageTime>,
        signature: SnapshotRefreshCoordinator.Signature,
        dirtyToken: Long,
        plan: SnapshotPlan,
    ) {
        try {
            if (snapshotCoordinator.isStale(request, context.sessionId, isDisposed())) return
            if (snapshotCoordinator.isApplied(signature)) return
            if (chatSession.snapshotDirtyToken() != dirtyToken) {
                log.debug("Skipping snapshot invalidated by a newer transcript mutation ($reason)")
                return
            }
            if (chatSession.prompting) {
                chatSession.markSnapshotDirty()
                return
            }
            val applied = conversation.writeTransaction {
                if (!conversation.applySnapshot(plan.merged, plan.origins, snapshot)) return@writeTransaction false
                resetActiveStreamIds()
                applySnapshotUi(plan)
                true
            }
            if (!applied) {
                // The transcript refused the replace because a prompt was admitted
                // between the check above and the commit.
                chatSession.markSnapshotDirty()
                return
            }
            snapshotCoordinator.markApplied(signature)
            chatSession.clearSnapshotDirty(dirtyToken)
            log.info(
                "Applied durable session snapshot ($reason): " +
                    "messages=${snapshot.size}, sessionId=${context.sessionId}",
            )
            // The load-time reconcile runs at replay completion, before this
            // commit materializes the transcript: its candidate scan saw no
            // stale cards, so a restarted IDE never converged them (cards spin
            // "running" until the next prompt delivers the deferred settle
            // notice). Re-scan once the snapshot is actually in.
            reconcileBackgroundCards()
        } finally {
            finishSnapshot(request, reason)
        }
    }

    /** Every exit path releases the pipeline; a coalesced ask runs once, after this one. */
    private fun finishSnapshot(request: SnapshotRefreshCoordinator.Request, reason: String) {
        if (!snapshotCoordinator.finish(request)) return
        refreshSnapshot("coalesced:$reason")
    }

    private fun loadFromBackend() {
        snapshotCoordinator.advanceEpoch()
        snapshotCoordinator.forgetApplied()
        // Everything this load applies is the transcript as of load start. A
        // prompt admitted afterwards owns the transcript, and the queued load
        // work must not reset or re-finish it.
        val loadEpoch = snapshotCoordinator.currentEpoch()
        chatSession.status.loadStarted(MyMessageBundle.message("session.status.loading"))
        resetTurnState()
        val start = System.currentTimeMillis()
        val maxAttempts = 6
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                val isNew = service.isNewSession(chatSession.id)
                replay.reset(project, chatSession.id)
                anonymousUserReplay.reset()
                enqueueSessionUiUpdate {
                    if (snapshotCoordinator.currentEpoch() != loadEpoch) return@enqueueSessionUiUpdate
                    conversation.restore(emptyList())
                    resetActiveMessage()
                }
                val localReadsAt = System.currentTimeMillis()
                sessionOptions.updateConfigOptions(
                    service.loadSession(chatSession.id, replay = !isNew || isSideChat(), sideChat = isSideChat()),
                    isNew,
                )
                sessionOptions.restoreRememberedEffort()
                val loadRpcAt = System.currentTimeMillis()
                val cachedCommands = service.getAvailableCommands(chatSession.id)
                val cachedUsage = service.getCachedUsage(chatSession.id)
                val serverMessages = runCatching { service.sessionMessages(chatSession.id) }
                    .onFailure { log.debug("Session messages unavailable for ${chatSession.id}", it) }
                    .getOrElse { emptyList() }
                val usage = cachedUsage ?: runCatching { service.sessionUsage(serverMessages) }
                    .onFailure { log.debug("HTTP replay usage unavailable, sessionId=${chatSession.id}", it) }
                    .getOrNull()
                enqueueSessionUiUpdate {
                    chatSession.status.loadProgressCleared()
                    replay.markComplete()
                    reconcileBackgroundCards()
                }
                sessionCommands.acceptCachedCommands(cachedCommands)
                usage?.let { applyUsage(Triple(it.first, it.second, 0L)) }
                if (service.cachedCommandEntries().isEmpty()) {
                    runCatching { service.commandEntries() }
                        .onFailure { log.warn("Failed to preload command registry for ${chatSession.id}", it) }
                }
                markLoadSucceeded()
                chatSession.status.loadReady(MyMessageBundle.message("session.status.connected"))
                restoreEditedFiles()
                val diffAt = System.currentTimeMillis()
                log.info(
                    "loadSession: ${chatSession.id} ready in ${System.currentTimeMillis() - start}ms " +
                        "(attempt $attempt) — localReads=${localReadsAt - start}ms " +
                        "loadRpc=${loadRpcAt - localReadsAt}ms sessionDiff=${diffAt - loadRpcAt}ms",
                )
                dispatchReadyCallbacks()
                restoreReplayedMessageTimes(
                    serverMessages.drop(inheritedMessages() ?: 0),
                    loadEpoch,
                )
                enqueueSessionUiUpdate {
                    if (snapshotCoordinator.currentEpoch() == loadEpoch) runReplaySafetyNet()
                }
                enqueueSessionUiUpdate {
                    replay.clearRuntimeState()
                    if (!isNew || isSideChat()) {
                        // A prompt started since the replay fetch means these rows predate
                        // it; refetch instead of committing a pre-prompt transcript.
                        refreshSnapshot(
                            "load",
                            serverMessages.takeIf { loadEpoch == snapshotCoordinator.currentEpoch() },
                        )
                    }
                }
                ApplicationManager.getApplication().executeOnPooledThread {
                    sessionOptions.applyCatalogRefresh()
                }
                onLoadFinished(true)
                return
            } catch (error: Exception) {
                lastError = error
                log.warn("Backend load attempt $attempt/$maxAttempts failed for session ${chatSession.id}", error)
                if (attempt < maxAttempts) {
                    chatSession.status.loadStarted(MyMessageBundle.message("session.status.loading"))
                    // Exponential backoff: a cold-start backend can stall a
                    // directory's instance for tens of seconds (e.g. a timed-out
                    // models.dev fetch), which a flat 2s x 5 retry window cannot
                    // outlast — 2/4/8/16s spans ~30s of waiting.
                    Thread.sleep(2_000L * (1L shl (attempt - 1)))
                }
            }
        }
        chatSession.status.loadFailed(MyMessageBundle.message("session.status.load.failed"))
        onLoadFinished(false)
        lastError?.let(reportLoadFailure)
        log.warn("Backend load failed after $maxAttempts attempts for session ${chatSession.id}", lastError)
    }

    private fun dispatchReadyCallbacks() {
        consumeOnReady()?.let { callback ->
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed && !chatSession.lifecycle.isDisposed) callback()
            }
        }
        consumeAutoSendOnReady()?.let { prompt ->
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed && !sendPrompt(prompt)) {
                    chatSession.restoreDraft = prompt
                }
            }
        }
    }

    private fun restoreReplayedMessageTimes(serverMessages: List<DevEcoHttpApi.SessionMessageTime>, loadEpoch: Long) {
        serverMessageCache = serverMessages
        enqueueSessionUiUpdate replayTimes@{
            if (snapshotCoordinator.currentEpoch() != loadEpoch) return@replayTimes
            if (serverMessages.isEmpty()) {
                conversation.writeTransaction {
                    conversation.applyReplayMetadata(emptyList())
                }
                return@replayTimes
            }
            val metadata = conversation.writeTransaction {
                val metadata = conversation.applyReplayMetadata(serverMessages)
                val withDividers = withCompactionDividers(conversation.items(), serverMessages)
                if (withDividers.size != conversation.items().size) {
                    conversation.restore(withDividers)
                }
                metadata
            }
            if (metadata.localUserCount != metadata.serverUserCount) {
                log.warn(
                    "restoreReplayedMessageTimes: local USER count (${metadata.localUserCount}) != " +
                        "server USER count (${metadata.serverUserCount}) for session ${chatSession.id}; " +
                        "timestamps may be misaligned",
                )
            }
            if (metadata.missingAgentIds.isNotEmpty()) {
                log.warn(
                    "restoreReplayedMessageTimes: ${metadata.missingAgentIds.size} AGENT message(s) " +
                        "not found in server messages for session ${chatSession.id}; marked as complete",
                )
            }
        }
    }

    private fun withCompactionDividers(
        rows: List<ConversationItem>,
        serverMessages: List<DevEcoHttpApi.SessionMessageTime>,
    ): List<ConversationItem> {
        val compactionUsers = serverMessages.filter { it.role == "user" && it.hasCompactionPart }
        if (compactionUsers.isEmpty()) return rows
        val summaryIdByParentId = serverMessages
            .filter { it.role == "assistant" && it.parentID != null }
            .associate { it.parentID!! to it.id }
        val inserts = compactionUsers.map { user ->
            val summaryId = summaryIdByParentId[user.id]
            val summaryAnchors = listOfNotNull(
                summaryId?.let { id -> rows.indexOfFirst { it.id == id }.takeIf { it >= 0 } },
                summaryId?.let { id -> rows.indexOfFirst { it.id == "thought-$id" }.takeIf { it >= 0 } },
            )
            val anchor = summaryAnchors.minOrNull()
                ?: rows.indexOfFirst { it is ConversationItem.User && it.createdAt > user.createdAt }
                    .takeIf { it >= 0 }
                ?: rows.size
            anchor to ConversationItem.system(
                id = "TURN-${user.id}",
                title = "",
                text = "",
                role = org.deveco.code.session.model.conversation.SystemRole.COMPACTION_DIVIDER,
                createdAt = user.createdAt,
            )
        }
        val result = rows.toMutableList()
        var offset = 0
        inserts.sortedBy { it.first }.forEach { (index, divider) ->
            result.add(index + offset, divider)
            offset++
        }
        return result
    }

    private fun runReplaySafetyNet() {
        val result = conversation.finishReplay(
            messages = serverMessageCache,
            interruptedUserIndices = replay.interruptedIndices,
            userMessageCount = replay.userMessageCount,
        )
        if (result.completed > 0) {
            log.debug(
                "Safety net: marked ${result.completed} AGENT message(s) as complete " +
                    "for session ${chatSession.id}",
            )
        }
        serverMessageCache = emptyList()
    }
}

internal data class ReplayContextSelection(val attachments: List<PromptPart>, val fileReferences: List<FileReference>)

/**
 * Legacy plugin decorations are a complete display source when present. Server context is only
 * the fallback, so replay never combines the same attachment from both sources.
 */
internal fun selectReplayContext(
    serverPrompt: Prompt?,
    cachedAttachments: List<PromptPart>,
    cachedFileReferences: List<FileReference>,
): ReplayContextSelection = ReplayContextSelection(
    attachments = cachedAttachments.ifEmpty { serverPrompt?.attachmentParts.orEmpty() },
    fileReferences = cachedFileReferences.ifEmpty { serverPrompt?.toFileReferences().orEmpty() },
)
