package org.deveco.code.session.ledger

/**
 * Reconciles capture-wait/pending entries with the capture service. Remote calls run
 * outside [lock]; only event checks and local journal updates hold the lock.
 */
internal class FileCaptureReconciler(
    private val lock: Any,
    private val sessionId: String,
    private val captures: FileCaptureSource,
    private val events: () -> List<LedgerEvent>,
    private val activeBranchId: () -> String,
    private val requiresExecutionCapture: (String?) -> Boolean,
    private val prefetchCaptureVersions: (ExternalFileCapture) -> Map<String, FileLedgerNoticeReason>,
    private val completeExternalCapture: (
        ExternalFileCapture,
        String?,
        String,
        MutableList<FileLedgerNotice>,
        Map<String, FileLedgerNoticeReason>,
    ) -> CaptureImportResult,
    private val markCaptureDone: (LedgerEvent, String) -> Unit,
    private val completePendingCall: (
        LedgerEvent?,
        MutableList<FileLedgerNotice>,
    ) -> List<FileLedgerNotice>,
    private val callNotices: MutableMap<String, List<FileLedgerNotice>>,
) {
    private fun <T> locked(block: () -> T): T = synchronized(lock) { block() }

    fun reconcile(turnId: String? = null) {
        reconcileCommitted(turnId)
        reconcileWaits(turnId)
    }

    private fun reconcileCommitted(turnId: String?) {
        val candidates = locked {
            val currentEvents = events()
            val bindings = LedgerEventTopology.turnBindings(currentEvents)
            pendingByCall(currentEvents, bindings, turnId).keys to
                shellBindingsByCall(currentEvents, bindings, turnId).keys
        }
        if (candidates.first.isEmpty() && candidates.second.isEmpty()) return
        val receipts = runCatching { captures.all(sessionId) }.getOrNull() ?: return
        val receiptsByCall = receipts.asSequence()
            .mapNotNull { capture -> capture.callId?.let { it to capture } }
            .toMap()
        val committedByCall = receipts.asSequence()
            .filter { it.committed }
            .mapNotNull { capture -> capture.callId?.let { it to capture } }
            .toMap()
        val matchedCommitted = committedByCall.filter { (callId, capture) ->
            callId in candidates.first ||
                capture.adapter.equals(
                    FileChangeLedger.SHELL_CAPTURE_ADAPTER,
                    ignoreCase = true,
                ) &&
                callId in candidates.second
        }.values
            .distinctBy { it.captureId }
        val prefetchedFailures = matchedCommitted.associate { capture ->
            capture.captureId to prefetchCaptureVersions(capture)
        }
        locked {
            val currentEvents = events()
            val bindings = LedgerEventTopology.turnBindings(currentEvents)
            val pendingByCall = pendingByCall(currentEvents, bindings, turnId)
            val shellBindingsByCall = shellBindingsByCall(currentEvents, bindings, turnId)
            for ((callId, capture) in committedByCall) {
                val pending = pendingByCall[callId]
                val source = pending ?: if (
                    capture.adapter.equals(FileChangeLedger.SHELL_CAPTURE_ADAPTER, ignoreCase = true)
                ) {
                    shellBindingsByCall[callId]
                } else {
                    null
                }
                if (source == null) continue
                val result = completeExternalCapture(
                    capture,
                    LedgerEventTopology.resolvedTurnId(source, bindings),
                    source.branchId ?: activeBranchId(),
                    callNotices[callId].orEmpty().toMutableList(),
                    prefetchedFailures[capture.captureId].orEmpty(),
                )
                if (result.notices.isNotEmpty()) callNotices[callId] = result.notices
            }
            val settledTurns = currentEvents.asSequence()
                .filter { it.type == TURN_SETTLED }
                .mapNotNull { it.turnId }
                .toSet()
            val now = System.currentTimeMillis()
            for ((callId, binding) in shellBindingsByCall) {
                val receipt = receiptsByCall[callId]
                if (receipt?.committed == true) continue
                if (receipt != null && !captureExpired(receipt, now)) continue
                val resolvedTurnId = LedgerEventTopology.resolvedTurnId(binding, bindings) ?: continue
                if (resolvedTurnId in settledTurns || (turnId != null && resolvedTurnId == turnId)) {
                    markCaptureDone(binding, resolvedTurnId)
                }
            }
            for ((callId, pending) in pendingByCall) {
                val receipt = receiptsByCall[callId] ?: continue
                if (receipt.committed || !captureExpired(receipt, now)) continue
                val resolvedTurnId = LedgerEventTopology.resolvedTurnId(pending, bindings) ?: continue
                if (resolvedTurnId in settledTurns || (turnId != null && resolvedTurnId == turnId)) {
                    markCaptureDone(pending, resolvedTurnId)
                }
            }
        }
    }

    private fun captureExpired(capture: ExternalFileCapture, now: Long): Boolean =
        capture.timestamp?.let { timestamp -> now - timestamp >= CAPTURE_ORPHAN_TIMEOUT_MILLIS } == true

    private fun shellBindingsByCall(
        events: List<LedgerEvent>,
        bindings: Map<String, String>,
        turnId: String?,
    ): Map<String, LedgerEvent> = events.filter { event ->
        event.type == TURN_BINDING &&
            event.captureAdapter.equals(FileChangeLedger.SHELL_CAPTURE_ADAPTER, ignoreCase = true) &&
            !event.callId.isNullOrBlank() &&
            LedgerEventTopology.resolvedTurnId(event, bindings) != null &&
            (turnId == null || LedgerEventTopology.resolvedTurnId(event, bindings) == turnId) &&
            events.none { mutation ->
                mutation.mutation?.callId == event.callId
            } &&
            events.none { it.type == CAPTURE_DONE && it.callId == event.callId }
    }.associateBy { it.callId.orEmpty() }

    private fun pendingByCall(
        events: List<LedgerEvent>,
        bindings: Map<String, String>,
        turnId: String?,
    ): Map<String, LedgerEvent> = events.filter { event ->
        val transactionId = event.transactionId
        event.type in setOf(PENDING, CAPTURE_WAIT) &&
            !event.callId.isNullOrBlank() &&
            LedgerEventTopology.resolvedTurnId(event, bindings) != null &&
            (turnId == null || LedgerEventTopology.resolvedTurnId(event, bindings) == turnId) &&
            events.none { mutation ->
                mutation.mutation?.callId == event.callId ||
                    (transactionId != null && mutation.mutation?.transactionId == transactionId)
            } &&
            events.none { it.type == CAPTURE_DONE && it.callId == event.callId }
    }.associateBy { it.callId.orEmpty() }

    private fun reconcileWaits(turnId: String?) {
        val hasWaits = locked { waits(events(), turnId).isNotEmpty() }
        if (!hasWaits) return
        val protocol = runCatching { captures.protocol() }.getOrNull() ?: return
        if (!protocol.reachable) return
        locked {
            val currentEvents = events()
            val bindings = LedgerEventTopology.turnBindings(currentEvents)
            for (wait in waits(currentEvents, turnId)) {
                val adapter = wait.captureAdapter
                if (protocol.known && protocol.captureEnabled && requiresExecutionCapture(adapter)) continue
                val pending = currentEvents.lastOrNull {
                    it.type == PENDING && it.callId == wait.callId
                }?.let { event ->
                    event.copy(
                        turnId = LedgerEventTopology.resolvedTurnId(event, bindings)
                            ?: LedgerEventTopology.resolvedTurnId(wait, bindings),
                    )
                }
                completePendingCall(pending, callNotices[wait.callId].orEmpty().toMutableList())
            }
        }
    }

    private fun waits(events: List<LedgerEvent>, turnId: String?): List<LedgerEvent> {
        val bindings = LedgerEventTopology.turnBindings(events)
        return events.filter { wait ->
            wait.type == CAPTURE_WAIT &&
                wait.transactionId == null &&
                !wait.callId.isNullOrBlank() &&
                LedgerEventTopology.resolvedTurnId(wait, bindings) != null &&
                (turnId == null || LedgerEventTopology.resolvedTurnId(wait, bindings) == turnId) &&
                events.none {
                    it.mutation?.callId == wait.callId ||
                        (it.type == CAPTURE_DONE && it.callId == wait.callId)
                }
        }
    }

    private companion object {
        const val PENDING = "pending"
        const val CAPTURE_WAIT = "capture-wait"
        const val CAPTURE_DONE = "capture-done"
        const val TURN_BINDING = "turn-binding"
        const val TURN_SETTLED = "turn-settled"
        const val CAPTURE_ORPHAN_TIMEOUT_MILLIS = 5 * 60 * 1000L
    }
}
