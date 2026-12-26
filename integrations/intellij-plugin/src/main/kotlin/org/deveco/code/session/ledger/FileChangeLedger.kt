package org.deveco.code.session.ledger

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.util.PluginStateFiles
import java.nio.file.Path
import java.util.UUID

internal class FileChangeLedger private constructor(
    private val store: FileLedgerStore,
    private val sessionId: String,
    private val workingDirectory: Path?,
    private val captures: FileCaptureSource,
) {
    private val log = Logger.getInstance(FileChangeLedger::class.java)
    private val sequenceLock = Any()
    private val projection = TurnChangeProjection(store, workingDirectory)
    private val turnRestorePlanner by lazy {
        TurnRestorePlanner(workingDirectory, store, projection, ::effectiveMutations)
    }
    private val captureImporter by lazy {
        FileCaptureImporter(store, sessionId, workingDirectory, ::nextSequence, ::previousMutation)
    }
    private val callNotices = HashMap<String, List<FileLedgerNotice>>()
    private val reconciler = FileCaptureReconciler(
        lock = sequenceLock,
        sessionId = sessionId,
        captures = captures,
        events = ::events,
        activeBranchId = ::activeBranchId,
        requiresExecutionCapture = ::requiresExecutionCapture,
        prefetchCaptureVersions = ::prefetchCaptureVersions,
        completeExternalCapture = ::completeExternalCapture,
        markCaptureDone = { binding, resolvedTurnId ->
            appendNew(
                TYPE_CAPTURE_DONE,
                branchId = binding.branchId ?: MAIN_BRANCH,
                turnId = resolvedTurnId,
                callId = binding.callId,
                captureAdapter = binding.captureAdapter,
            )
        },
        completePendingCall = ::completePendingCall,
        callNotices = callNotices,
    )

    fun activeBranchId(): String = synchronized(sequenceLock) {
        events().lastOrNull { it.type == TYPE_BRANCH || it.type == TYPE_ACTIVE_BRANCH }?.branchId
            ?: MAIN_BRANCH
    }

    fun markMessage(branchId: String, messageId: String) {
        if (messageId.isBlank()) return
        synchronized(sequenceLock) {
            val events = events()
            if (events.any { it.type == TYPE_MESSAGE && it.branchId == branchId && it.messageId == messageId }) return
            appendNew(TYPE_MESSAGE, branchId = branchId, messageId = messageId)
        }
    }

    fun bindTurn(callId: String, turnId: String) {
        bindTurn(callId, turnId, null)
    }

    fun bindTurn(
        callId: String,
        turnId: String,
        captureAdapter: String?,
    ) {
        if (callId.isBlank() || turnId.isBlank()) return
        synchronized(sequenceLock) {
            val events = events()
            val related = events.filter {
                it.callId == callId || it.mutation?.callId == callId
            }
            if (related.any { !it.turnId.isNullOrBlank() || !it.mutation?.turnId.isNullOrBlank() }) {
                return
            }
            val branchId = related.firstNotNullOfOrNull { it.mutation?.branchId ?: it.branchId }
                ?: activeBranchId()
            appendNew(
                TYPE_TURN_BINDING,
                branchId = branchId,
                callId = callId,
                turnId = turnId,
                captureAdapter = captureAdapter,
            )
        }
    }

    fun beginToolCall(
        callId: String,
        turnId: String?,
        adapter: String,
        edits: List<ToolEditTracker.FileEdit>,
        branchId: String = activeBranchId(),
    ): List<FileLedgerNotice> {
        if (callId.isBlank() || turnId.isNullOrBlank() || edits.isEmpty()) {
            return emptyList()
        }
        return synchronized(sequenceLock) {
            val events = events()
            if (callNotices.containsKey(callId) ||
                events.any { it.type == TYPE_PENDING && it.callId == callId && it.mutation == null }
            ) {
                return@synchronized callNotices[callId].orEmpty()
            }
            val captures = edits.map(::pendingForEdit)
            val notices = captures.mapNotNull { it.notice }.distinct()
            callNotices[callId] = notices
            val pending = captures.mapNotNull { it.pending }
            if (pending.isEmpty()) {
                return@synchronized notices
            }
            val transactionId = UUID.randomUUID().toString()
            appendNew(
                TYPE_PENDING,
                branchId = branchId,
                transactionId = transactionId,
                callId = callId,
                turnId = turnId,
                captureAdapter = adapter,
                role = FileMutationRole.EDIT,
                pending = pending,
            )
            notices
        }
    }

    fun completeToolCall(
        callId: String,
        turnId: String? = null,
        branchId: String = activeBranchId(),
    ): List<FileLedgerNotice> {
        if (callId.isBlank()) return emptyList()
        val captureResult = runCatching { captures.find(sessionId, callId) }
        val capture = captureResult.getOrNull()
        if (capture?.committed == true) prefetchCaptureVersions(capture)
        val protocol = if (captureResult.isSuccess && capture == null) {
            runCatching { captures.protocol() }.getOrNull()
        } else {
            null
        }
        return synchronized(sequenceLock) {
            val notices = callNotices[callId].orEmpty().toMutableList()
            val events = events()
            val pending = events.lastOrNull { it.type == TYPE_PENDING && it.callId == callId }
            if (captureResult.isFailure) {
                rememberCaptureWait(callId, turnId, branchId, pending?.captureAdapter)
                notices += pendingIncompleteNotices(pending)
                callNotices[callId] = notices.distinct()
                return@synchronized notices.distinct()
            }
            capture?.let { capture ->
                if (!capture.committed) {
                    rememberCaptureWait(capture, callId, turnId, branchId)
                    notices += capture.notices
                    notices += capture.files.map {
                        FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE)
                    }
                    callNotices[callId] = notices.distinct()
                    return@synchronized notices.distinct()
                }
                callNotices.remove(callId)
                return@synchronized completeExternalCapture(capture, turnId, branchId, notices).notices
            }
            val adapter = pending?.captureAdapter
            val shouldWait = protocol == null ||
                !protocol.reachable ||
                (protocol.known && protocol.captureEnabled && requiresExecutionCapture(adapter))
            if (shouldWait) {
                rememberCaptureWait(callId, turnId, branchId, adapter)
                notices += pendingIncompleteNotices(pending)
                callNotices[callId] = notices.distinct()
                return@synchronized notices.distinct()
            }
            callNotices.remove(callId)
            val result = completePendingCall(pending, notices)
            return@synchronized result
        }
    }

    fun importCommittedCaptureIfPresent(
        callId: String,
        turnId: String? = null,
    ): CaptureImportResult {
        if (callId.isBlank()) return CaptureImportResult(imported = false, notices = emptyList())
        val capture = runCatching { captures.find(sessionId, callId) }
            .getOrNull()
            ?.takeIf { it.committed }
            ?: return CaptureImportResult(imported = false, notices = emptyList())
        prefetchCaptureVersions(capture)
        return synchronized(sequenceLock) {
            val events = events()
            val bindings = LedgerEventTopology.turnBindings(events)
            val binding = events.lastOrNull {
                it.type == TYPE_TURN_BINDING && it.callId == callId
            }
            val pending = events.lastOrNull {
                it.type == TYPE_PENDING && it.callId == callId
            }
            val resolvedTurnId = turnId?.takeIf { it.isNotBlank() }
                ?: binding?.let { LedgerEventTopology.resolvedTurnId(it, bindings) }
                ?: pending?.let { LedgerEventTopology.resolvedTurnId(it, bindings) }
            val branchId = binding?.branchId ?: pending?.branchId ?: activeBranchId()
            val result = completeExternalCapture(
                capture,
                resolvedTurnId,
                branchId,
                callNotices[callId].orEmpty().toMutableList(),
            )
            if (result.notices.isNotEmpty()) callNotices[callId] = result.notices
            result
        }
    }

    private fun completePendingCall(
        pending: LedgerEvent?,
        notices: MutableList<FileLedgerNotice>,
    ): List<FileLedgerNotice> {
        if (pending == null) return notices.distinct()
        val events = events()
        val transactionId = pending.transactionId ?: return notices.distinct()
        if (events.any {
                it.mutation?.transactionId == transactionId || it.mutation?.callId == pending.callId
            }
        ) {
            return notices.distinct()
        }
        pending.pending.orEmpty().forEach { file ->
            completePendingFile(pending, file, store.snapshotResult(Path.of(file.resolvedPath)), notices)
        }
        return notices.distinct()
    }

    private fun pendingIncompleteNotices(pending: LedgerEvent?): List<FileLedgerNotice> =
        pending?.pending.orEmpty().map {
            FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE)
        }

    private fun requiresExecutionCapture(adapter: String?): Boolean {
        val normalized = adapter?.lowercase()?.removePrefix("ide_") ?: return true
        return normalized in EXECUTION_CAPTURE_ADAPTERS
    }

    private fun rememberCaptureWait(
        callId: String,
        turnId: String?,
        branchId: String,
        adapter: String?,
    ) {
        val events = events()
        if (events.any { it.type == TYPE_CAPTURE_WAIT && it.callId == callId }) return
        val pending = events.lastOrNull { it.type == TYPE_PENDING && it.callId == callId }
        appendNew(
            TYPE_CAPTURE_WAIT,
            branchId = branchId,
            turnId = turnId ?: pending?.turnId,
            callId = callId,
            captureAdapter = adapter ?: pending?.captureAdapter,
        )
    }

    private fun rememberCaptureWait(
        capture: ExternalFileCapture,
        callId: String?,
        turnId: String?,
        branchId: String,
    ) {
        if (callId.isNullOrBlank()) return
        val events = events()
        if (events.any {
                it.type == TYPE_CAPTURE_WAIT &&
                    it.callId == callId &&
                    it.transactionId == capture.captureId
            }
        ) {
            return
        }
        appendNew(
            TYPE_CAPTURE_WAIT,
            branchId = branchId,
            turnId = turnId ?: events.lastOrNull {
                it.type == TYPE_PENDING && it.callId == callId
            }?.turnId,
            transactionId = capture.captureId,
            callId = callId,
            captureAdapter = capture.adapter,
        )
    }

    private fun completeExternalCapture(
        capture: ExternalFileCapture,
        turnId: String?,
        branchId: String,
        notices: MutableList<FileLedgerNotice>,
    ): CaptureImportResult {
        if (!capture.committed) {
            rememberCaptureWait(capture, capture.callId, turnId, branchId)
            notices += capture.notices
            notices += capture.files.map {
                FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE)
            }
            return CaptureImportResult(imported = false, notices = notices.distinct())
        }
        val result = captureImporter.importCommitted(capture, turnId, branchId, notices)
        if (!result.imported && result.retryable) {
            rememberCaptureWait(capture, capture.callId, turnId, branchId)
            return result
        }
        if (result.imported && ChangeCardLog.enabled()) {
            log.info(
                "[change-card] session=$sessionId capture-import committed call=${capture.callId} " +
                    "turn=$turnId transaction=${capture.captureId} source=${capture.adapter}",
            )
        }
        closeLegacyPending(capture.callId, events())
        if (events().none {
                it.type == TYPE_CAPTURE_DONE && it.transactionId == capture.captureId
            }
        ) {
            appendNew(
                TYPE_CAPTURE_DONE,
                branchId = branchId,
                turnId = turnId,
                transactionId = capture.captureId,
                callId = capture.callId,
                captureAdapter = capture.adapter,
            )
        }
        return result
    }

    fun reconcilePendingCaptures(turnId: String? = null) = reconciler.reconcile(turnId)

    fun releaseMemory() = store.releaseMemory()

    fun settleTurn(branchId: String, turnId: String?) {
        if (turnId.isNullOrBlank()) return
        reconciler.reconcile(turnId)
        synchronized(sequenceLock) {
            val events = events()
            if (events.any {
                    it.type == TYPE_TURN_SETTLED &&
                        it.branchId == branchId &&
                        it.turnId == turnId
                }
            ) {
                return
            }
            appendNew(
                TYPE_TURN_SETTLED,
                branchId = branchId,
                turnId = turnId,
            )
        }
    }

    private fun closeLegacyPending(callId: String?, events: List<LedgerEvent>) {
        if (callId.isNullOrBlank()) return
        events.filter { it.type == TYPE_PENDING && it.callId == callId }.forEach { pending ->
            val transactionId = pending.transactionId ?: return@forEach
            if (events.any { it.mutation?.transactionId == transactionId }) return@forEach
            pending.pending.orEmpty().forEach { compensate(pending, it) }
        }
    }

    fun discardToolCall(callId: String): List<FileLedgerNotice> {
        if (callId.isBlank()) return emptyList()
        return synchronized(sequenceLock) {
            val notices = callNotices.remove(callId).orEmpty()
            val events = events()
            val pending = events.lastOrNull { it.type == TYPE_PENDING && it.callId == callId }
                ?: return@synchronized notices
            val transactionId = pending.transactionId ?: return@synchronized notices
            if (events.any { it.mutation?.transactionId == transactionId }) return@synchronized notices
            pending.pending.orEmpty().forEach { compensate(pending, it) }
            notices
        }
    }

    /**
     * Startup inspection never changes project files. An incomplete transaction
     * is left durable so the user can inspect the affected paths explicitly.
     */
    fun inspectIncomplete(): List<FileLedgerNotice> {
        val captureNotices = runCatching { captures.incomplete(sessionId) }.getOrDefault(emptyList())
        synchronized(sequenceLock) {
            val events = events()
            val ledger = events.filter { it.type == TYPE_PENDING }.flatMap { pending ->
                pending.pending.orEmpty().filterNot { file ->
                    events.any { event ->
                        val mutation = event.mutation ?: return@any false
                        mutation.transactionId == pending.transactionId &&
                            mutation.pathRaw == file.pathRaw
                    }
                }.map { FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE) }
            }
            val operations = events.filter { it.type == TYPE_MESSAGE_OPERATION }.filter { operation ->
                events.none {
                    it.type == TYPE_MESSAGE_OPERATION_DONE &&
                        it.transactionId == operation.transactionId
                }
            }.flatMap { it.pending.orEmpty() }.map {
                FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE)
            }
            val waits = LedgerEventTopology.unresolvedCaptureWaits(events).map { wait ->
                FileLedgerNotice(
                    wait.captureAdapter?.takeIf { it.isNotBlank() } ?: wait.callId.orEmpty(),
                    FileLedgerNoticeReason.CAPTURE_INCOMPLETE,
                )
            }
            return (ledger + operations + waits + captureNotices).distinct()
        }
    }

    fun beginMessageRestoreOperation(plan: MessageRestorePlan): String = synchronized(sequenceLock) {
        val transactionId = UUID.randomUUID().toString()
        val pending = plan.actions.map { action ->
            PendingFileRecord(
                pathRaw = action.pathRaw,
                resolvedPath = action.path.toString(),
                beforeVersionId = action.expectedVersionId,
                afterVersionId = action.targetVersionId,
                intendedOperation = ledgerOperationBetween(action.expectedVersionId, action.targetVersionId),
            )
        }
        appendNew(
            TYPE_MESSAGE_OPERATION,
            branchId = plan.parentBranchId,
            messageId = plan.messageId,
            transactionId = transactionId,
            role = FileMutationRole.MESSAGE_RESTORE,
            pending = pending,
        )
        transactionId
    }

    fun resolveMessageRestoreOperation(transactionId: String) {
        if (transactionId.isBlank()) return
        synchronized(sequenceLock) {
            val events = events()
            if (events.any {
                    it.type == TYPE_MESSAGE_OPERATION_DONE &&
                        it.transactionId == transactionId
                }
            ) {
                return
            }
            appendNew(
                TYPE_MESSAGE_OPERATION_DONE,
                transactionId = transactionId,
                role = FileMutationRole.MESSAGE_RESTORE,
            )
        }
    }

    fun projectTurn(branchId: String, turnId: String?): List<ChangeEntry> =
        projectTurnView(branchId, turnId).changes

    fun projectTurnView(branchId: String, turnId: String?): TurnLedgerView {
        if (turnId.isNullOrBlank()) return TurnLedgerView(emptyList(), null, false)
        reconciler.reconcile()
        val mutations = synchronized(sequenceLock) { effectiveMutations(branchId) }
        val projected = projection.projectResult(mutations, turnId)
        val undone = when (
            mutations.lastOrNull {
                it.turnId == turnId &&
                    (it.role == FileMutationRole.UNDO || it.role == FileMutationRole.REDO)
            }?.role
        ) {
            FileMutationRole.UNDO -> true
            FileMutationRole.REDO -> false
            else -> null
        }
        return TurnLedgerView(projected.changes, undone, projected.ledgerBacked)
    }

    fun hasCommittedTurnEdits(branchId: String, turnId: String?): Boolean {
        if (turnId.isNullOrBlank()) return false
        reconciler.reconcile()
        val mutations = synchronized(sequenceLock) { effectiveMutations(branchId) }
        return projection.groups(mutations, turnId).any(projection::isCardEligible)
    }

    fun isTurnUndone(branchId: String, turnId: String?): Boolean? = synchronized(sequenceLock) {
        if (turnId.isNullOrBlank()) return null
        when (
            effectiveMutations(branchId).lastOrNull {
                it.turnId == turnId &&
                    (it.role == FileMutationRole.UNDO || it.role == FileMutationRole.REDO)
            }?.role
        ) {
            FileMutationRole.UNDO -> true
            FileMutationRole.REDO -> false
            else -> null
        }
    }

    fun prepareTurnRestore(
        branchId: String,
        turnId: String,
        undo: Boolean,
    ): LedgerRestorePlan = synchronized(sequenceLock) {
        turnRestorePlanner.prepare(branchId, turnId, undo)
    }

    fun applyTurnRestore(
        plan: LedgerRestorePlan,
        undo: Boolean,
        locksHeld: Boolean = false,
        execute: ((() -> Unit) -> Unit) = { it() },
    ): LedgerRestoreReceipt {
        if (plan.blocked.isNotEmpty()) throw LedgerRestoreConflict(plan.blocked.keys.first())
        return applyActions(
            actions = plan.actions,
            branchId = plan.branchId,
            turnId = plan.turnId,
            messageId = plan.messageId,
            callId = null,
            role = if (undo) FileMutationRole.UNDO else FileMutationRole.REDO,
            adapter = if (undo) "turn-undo" else "turn-redo",
            locksHeld = locksHeld,
            execute = execute,
        )
    }

    fun prepareMessageRestore(
        parentBranchId: String,
        messageId: String,
        turnId: String,
    ): MessageRestorePlan = synchronized(sequenceLock) {
        MessageRestorePlanner(
            store = store,
            workingDirectory = workingDirectory,
            events = ::events,
            effectiveMutations = ::effectiveMutations,
            messageSequence = ::messageSequence,
            messageOrder = ::messageOrder,
        ).prepare(parentBranchId, messageId, turnId)
    }

    fun forkForMessageRestore(plan: MessageRestorePlan): String {
        synchronized(sequenceLock) {
            val branchId = "branch-${UUID.randomUUID()}"
            appendNew(
                TYPE_BRANCH,
                branchId = branchId,
                parentBranchId = plan.parentBranchId,
                forkSequence = plan.forkSequence,
                excludedTurnIds = plan.excludedTurnIds,
            )
            return branchId
        }
    }

    fun activateBranch(branchId: String) {
        synchronized(sequenceLock) {
            appendNew(TYPE_ACTIVE_BRANCH, branchId = branchId)
        }
    }

    fun applyMessageRestore(
        plan: MessageRestorePlan,
        branchId: String,
        locksHeld: Boolean = false,
        execute: ((() -> Unit) -> Unit) = { it() },
    ): LedgerRestoreReceipt = applyActions(
        actions = plan.actions,
        branchId = branchId,
        turnId = null,
        messageId = plan.messageId,
        callId = null,
        role = FileMutationRole.MESSAGE_RESTORE,
        adapter = "edit-revert-files",
        locksHeld = locksHeld,
        execute = execute,
    )

    fun rollback(
        receipt: LedgerRestoreReceipt,
        locksHeld: Boolean = false,
        execute: ((() -> Unit) -> Unit) = { it() },
    ): Boolean {
        if (receipt.applied.isEmpty()) return true
        return runCatching {
            val inverse = receipt.applied.map {
                LedgerRestoreAction(it.pathRaw, it.path, it.afterVersionId, it.beforeVersionId)
            }
            applyActions(
                actions = inverse,
                branchId = activeBranchId(),
                turnId = null,
                messageId = null,
                callId = receipt.transactionId,
                role = FileMutationRole.MESSAGE_ROLLBACK,
                adapter = "edit-revert-rollback",
                locksHeld = locksHeld,
                execute = execute,
            )
        }.isSuccess
    }

    private fun applyActions(
        actions: List<LedgerRestoreAction>,
        branchId: String,
        turnId: String?,
        messageId: String?,
        callId: String?,
        role: FileMutationRole,
        adapter: String,
        locksHeld: Boolean = false,
        execute: ((() -> Unit) -> Unit) = { it() },
    ): LedgerRestoreReceipt {
        if (actions.isEmpty()) return LedgerRestoreReceipt(UUID.randomUUID().toString(), emptyList())
        if (locksHeld) {
            return applyLockedActions(actions, branchId, turnId, messageId, callId, role, adapter, execute)
        }
        return PathMutationLocks.withLocks(actions.map { it.path }) {
            applyLockedActions(actions, branchId, turnId, messageId, callId, role, adapter, execute)
        }
    }

    private fun applyLockedActions(
        actions: List<LedgerRestoreAction>,
        branchId: String,
        turnId: String?,
        messageId: String?,
        callId: String?,
        role: FileMutationRole,
        adapter: String,
        execute: ((() -> Unit) -> Unit),
    ): LedgerRestoreReceipt = synchronized(sequenceLock) {
        val checked = actions.map { action ->
            val current = store.snapshot(action.path)
                ?: throw LedgerRestoreConflict(action.pathRaw)
            if (current.versionId != action.expectedVersionId) throw LedgerRestoreConflict(action.pathRaw)
            action.copy(expectedVersionId = current.versionId)
        }
        val transactionId = UUID.randomUUID().toString()
        val pending = checked.map { action ->
            PendingFileRecord(
                pathRaw = action.pathRaw,
                resolvedPath = action.path.toString(),
                beforeVersionId = action.expectedVersionId,
                afterVersionId = action.targetVersionId,
                intendedOperation = ledgerOperationBetween(action.expectedVersionId, action.targetVersionId),
            )
        }
        val event = appendNew(
            TYPE_PENDING,
            branchId = branchId,
            transactionId = transactionId,
            callId = callId,
            turnId = turnId,
            messageId = messageId,
            captureAdapter = adapter,
            role = role,
            pending = pending,
        )
        val applied = ArrayList<AppliedLedgerRestore>()
        try {
            execute {
                for (action in checked) {
                    FileLedgerRestorer.apply(action, store)
                    applied += AppliedLedgerRestore(
                        pathRaw = action.pathRaw,
                        path = action.path,
                        beforeVersionId = action.expectedVersionId,
                        afterVersionId = action.targetVersionId,
                        operation = ledgerOperationBetween(action.expectedVersionId, action.targetVersionId),
                    )
                }
            }
        } catch (failure: Throwable) {
            val failed = if (applied.isEmpty()) {
                emptyList()
            } else {
                runCatching {
                    var paths = emptyList<String>()
                    execute {
                        paths = FileLedgerRestorer.compensate(applied.asReversed(), store)
                    }
                    paths
                }.getOrElse { listOf("*") }
            }
            if (failed.isEmpty()) {
                event.pending.orEmpty().forEach { compensate(event, it) }
            }
            if (failed.isNotEmpty()) throw LedgerCompensationException(failed, failure)
            throw failure
        }
        applied.forEach { recordCommitted(event, it) }
        LedgerRestoreReceipt(transactionId, applied)
    }

    private fun pendingForEdit(edit: ToolEditTracker.FileEdit): PendingEditCapture {
        val resolved = resolveLedgerPath(edit.path, workingDirectory)
            ?: return PendingEditCapture(notice = ledgerNotice(edit.path, FileLedgerNoticeReason.UNSAFE_PATH))
        val target = when (val result = store.snapshotResult(resolved)) {
            is FileSnapshotResult.Ready -> result.version
            is FileSnapshotResult.Failed ->
                return PendingEditCapture(notice = ledgerNotice(edit.path, result.reason))
        }
        if (edit.isMove) {
            val previousRaw = edit.originalPath
                ?: return PendingEditCapture(notice = ledgerNotice(edit.path, FileLedgerNoticeReason.UNSAFE_PATH))
            val previous = resolveLedgerPath(previousRaw, workingDirectory)
                ?: return PendingEditCapture(
                    notice = ledgerNotice(previousRaw, FileLedgerNoticeReason.UNSAFE_PATH),
                )
            val previousSnapshot = when (val result = store.snapshotResult(previous)) {
                is FileSnapshotResult.Ready -> result.version
                is FileSnapshotResult.Failed ->
                    return PendingEditCapture(notice = ledgerNotice(previousRaw, result.reason))
            }
            return PendingEditCapture(
                pending = PendingFileRecord(
                    pathRaw = edit.path,
                    resolvedPath = resolved.toString(),
                    previousPathRaw = previousRaw,
                    resolvedPreviousPath = previous.toString(),
                    beforeVersionId = previousSnapshot.versionId,
                    previousBeforeVersionId = target.versionId,
                    intendedOperation = FileCaptureOperation.MOVE,
                ),
            )
        }
        return PendingEditCapture(
            pending = PendingFileRecord(
                pathRaw = edit.path,
                resolvedPath = resolved.toString(),
                beforeVersionId = target.versionId,
                intendedOperation = ledgerIntendedOperation(target.versionId, null),
            ),
        )
    }

    private fun completePendingFile(
        pending: LedgerEvent,
        file: PendingFileRecord,
        target: FileSnapshotResult,
        notices: MutableList<FileLedgerNotice>,
    ) {
        when (target) {
            is FileSnapshotResult.Ready -> completePendingFile(pending, file, target.version)
            is FileSnapshotResult.Failed -> {
                notices += FileLedgerNotice(file.pathRaw, target.reason)
                compensate(pending, file)
            }
        }
    }

    private fun completePendingFile(
        pending: LedgerEvent,
        file: PendingFileRecord,
        targetVersion: FileContentVersion?,
    ) {
        if (targetVersion == null) {
            compensate(pending, file)
            return
        }
        val move = file.intendedOperation == FileCaptureOperation.MOVE
        if (move) completeMove(pending, file, targetVersion) else completeFile(pending, file, targetVersion)
    }

    private fun completeMove(
        pending: LedgerEvent,
        file: PendingFileRecord,
        target: FileContentVersion,
    ) {
        val source = file.resolvedPreviousPath?.let { store.snapshot(Path.of(it)) }
        val valid = target.exists &&
            source != null &&
            !source.exists &&
            store.hasVersion(file.previousBeforeVersionId ?: MISSING_FILE_VERSION)
        if (!valid) {
            compensate(pending, file)
            return
        }
        appendMutation(
            pending = pending,
            pathRaw = file.pathRaw,
            previousPathRaw = file.previousPathRaw,
            operation = FileCaptureOperation.MOVE,
            beforeVersionId = file.beforeVersionId,
            afterVersionId = target.versionId,
            targetBeforeVersionId = file.previousBeforeVersionId,
            previousMutationId = previousMutation(pending.branchId, file.pathRaw),
            state = FileMutationState.COMMITTED,
        )
    }

    private fun completeFile(
        pending: LedgerEvent,
        file: PendingFileRecord,
        target: FileContentVersion,
    ) {
        if (target.versionId == file.beforeVersionId) {
            compensate(pending, file)
            return
        }
        appendMutation(
            pending = pending,
            pathRaw = file.pathRaw,
            operation = ledgerOperationBetween(file.beforeVersionId, target.versionId),
            beforeVersionId = file.beforeVersionId,
            afterVersionId = target.versionId,
            previousMutationId = previousMutation(pending.branchId, file.pathRaw),
            state = FileMutationState.COMMITTED,
        )
    }

    private fun compensate(pending: LedgerEvent, file: PendingFileRecord) {
        appendMutation(
            pending = pending,
            pathRaw = file.pathRaw,
            operation = file.intendedOperation ?: FileCaptureOperation.UPDATE,
            beforeVersionId = file.beforeVersionId,
            afterVersionId = file.afterVersionId ?: file.beforeVersionId,
            previousMutationId = previousMutation(pending.branchId, file.pathRaw),
            state = FileMutationState.COMPENSATED,
        )
    }

    private fun recordCommitted(event: LedgerEvent, applied: AppliedLedgerRestore) {
        appendMutation(
            pending = event,
            pathRaw = applied.pathRaw,
            operation = applied.operation,
            beforeVersionId = applied.beforeVersionId,
            afterVersionId = applied.afterVersionId,
            previousMutationId = previousMutation(event.branchId, applied.pathRaw),
            state = FileMutationState.COMMITTED,
        )
    }
    private fun appendMutation(
        pending: LedgerEvent,
        pathRaw: String,
        operation: FileCaptureOperation,
        beforeVersionId: String,
        afterVersionId: String,
        previousMutationId: String?,
        state: FileMutationState,
        previousPathRaw: String? = null,
        targetBeforeVersionId: String? = null,
    ) {
        val mutation = FileMutationRecord(
            mutationId = UUID.randomUUID().toString(),
            transactionId = pending.transactionId ?: UUID.randomUUID().toString(),
            sessionId = sessionId,
            branchId = pending.branchId ?: MAIN_BRANCH,
            messageId = pending.messageId,
            turnId = pending.turnId,
            callId = pending.callId,
            sequence = 0,
            pathRaw = pathRaw,
            previousPathRaw = previousPathRaw,
            targetBeforeVersionId = targetBeforeVersionId,
            operation = operation,
            beforeVersionId = beforeVersionId,
            afterVersionId = afterVersionId,
            previousMutationId = previousMutationId,
            captureAdapter = pending.captureAdapter ?: "unknown",
            state = state,
            role = pending.role ?: FileMutationRole.EDIT,
        )
        val sequenced = mutation.copy(sequence = nextSequence())
        store.append(LedgerEvent(type = TYPE_MUTATION, mutation = sequenced))
        if (ChangeCardLog.enabled()) log.info(
            "[change-card] session=$sessionId mutation call=${sequenced.callId} turn=${sequenced.turnId} " +
                "path=${sequenced.pathRaw} source=${sequenced.captureAdapter} state=${sequenced.state}",
        )
    }

    private fun prefetchCaptureVersions(capture: ExternalFileCapture) {
        capture.files.forEach { file ->
            listOfNotNull(
                file.beforeVersionId,
                file.afterVersionId,
                file.targetBeforeVersionId,
            ).forEach { versionId ->
                runCatching { store.hasVersion(versionId) }
            }
        }
    }

    private fun previousMutation(branchId: String?, pathRaw: String): String? {
        val branch = branchId ?: activeBranchId()
        val key = ledgerPathKey(pathRaw, workingDirectory)
        return effectiveMutations(branch).lastOrNull {
            ledgerPathKey(it.pathRaw, workingDirectory) == key ||
                (it.previousPathRaw != null &&
                    ledgerPathKey(it.previousPathRaw, workingDirectory) == key)
        }?.mutationId
    }

    private fun effectiveMutations(branchId: String): List<FileMutationRecord> {
        return LedgerEventTopology.effectiveMutations(events(), branchId)
    }

    private fun messageSequence(branchId: String, messageId: String): Long? =
        LedgerEventTopology.messageSequence(events(), branchId, messageId)

    private fun messageOrder(branchId: String): Map<String, Long> =
        LedgerEventTopology.messageOrder(events(), branchId)

    private fun appendNew(
        type: String,
        branchId: String? = null,
        parentBranchId: String? = null,
        forkSequence: Long? = null,
        excludedTurnIds: Set<String>? = null,
        messageId: String? = null,
        transactionId: String? = null,
        callId: String? = null,
        turnId: String? = null,
        captureAdapter: String? = null,
        role: FileMutationRole? = null,
        pending: List<PendingFileRecord>? = null,
    ): LedgerEvent {
        val event = LedgerEvent(
            type = type,
            sequence = nextSequence(),
            branchId = branchId,
            parentBranchId = parentBranchId,
            forkSequence = forkSequence,
            excludedTurnIds = excludedTurnIds,
            messageId = messageId,
            transactionId = transactionId,
            callId = callId,
            turnId = turnId,
            captureAdapter = captureAdapter,
            role = role,
            pending = pending,
        )
        store.append(event)
        return event
    }

    private fun nextSequence(): Long = synchronized(sequenceLock) { store.maxSequence() + 1 }

    private fun events(): List<LedgerEvent> = store.readEvents()

    companion object {
        const val SHELL_CAPTURE_ADAPTER = "shell"

        fun forSession(
            project: Project,
            sessionId: String,
            captures: FileCaptureSource,
        ): FileChangeLedger = forDirectory(
            root = sessionDirectory(project, sessionId),
            sessionId = sessionId,
            workingDirectory = project.basePath?.let(Path::of),
            captures = captures,
        )

        fun deleteSession(project: Project, sessionId: String) =
            FileLedgerMaintenance.deleteSession(project, sessionId)

        fun cleanupExpired(
            project: Project,
            activeSessionIds: Set<String>,
            now: Long = System.currentTimeMillis(),
        ) = FileLedgerMaintenance.cleanup(
            root = PluginStateFiles.path(project, "file-ledger"),
            activeSessionIds = activeSessionIds,
            limits = FileLedgerLimits.configured(),
            now = now,
        )

        fun retainedSessionIds(): Set<String> = FileLedgerMaintenance.retainedSessionIds()

        fun forDirectory(
            root: Path,
            sessionId: String,
            workingDirectory: Path?,
            captures: FileCaptureSource = FileCaptureJournal,
            limits: FileLedgerLimits = FileLedgerLimits.configured(),
        ): FileChangeLedger =
            FileChangeLedger(
                store = FileLedgerStore(
                    root,
                    limits.maxFileBytes,
                    limits.sessionQuotaBytes,
                    remoteVersion = { versionId -> captures.readVersion(sessionId, versionId) },
                ),
                sessionId = sessionId,
                workingDirectory = workingDirectory,
                captures = captures,
            )

        internal fun sessionDirectory(project: Project, sessionId: String): Path =
            PluginStateFiles.path(project, "file-ledger").resolve(sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_"))
    }
}
