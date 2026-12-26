package org.deveco.code.session.ledger

internal object LedgerEventTopology {
    fun turnBindings(events: List<LedgerEvent>): Map<String, String> = buildMap {
        for (event in events) {
            val callId = event.callId ?: event.mutation?.callId ?: continue
            val turnId = event.turnId?.takeIf { it.isNotBlank() }
                ?: event.mutation?.turnId?.takeIf { it.isNotBlank() }
                ?: continue
            putIfAbsent(callId, turnId)
        }
    }

    fun resolvedTurnId(event: LedgerEvent, bindings: Map<String, String>): String? =
        event.turnId?.takeIf { it.isNotBlank() }
            ?: event.callId?.let(bindings::get)

    fun effectiveMutations(events: List<LedgerEvent>, branchId: String): List<FileMutationRecord> {
        val bindings = turnBindings(events)
        val branches = branchDefinitions(events)
        val mutations = events.mapNotNull { it.mutation }
            .filter { it.state == FileMutationState.COMMITTED }
            .map { mutation ->
                if (!mutation.turnId.isNullOrBlank()) {
                    mutation
                } else {
                    mutation.copy(turnId = mutation.callId?.let(bindings::get))
                }
            }
        val selected = LinkedHashMap<String, FileMutationRecord>()
        val order = messageOrder(events, branchId)
        var current: String? = branchId
        var upper = Long.MAX_VALUE
        val excludedTurns = HashSet<String>()
        val visited = HashSet<String>()
        var inheritedForkSequence: Long? = null
        while (current != null && visited.add(current)) {
            val branch = branches[current]
            branch?.excludedTurnIds?.let(excludedTurns::addAll)
            val inheritedFork = inheritedForkSequence
            mutations.filter {
                it.branchId == current &&
                    it.sequence < upper &&
                    it.turnId?.takeIf(excludedTurns::contains) == null &&
                    (
                        inheritedFork == null ||
                            it.sequence < inheritedFork ||
                            (
                                it.role == FileMutationRole.EDIT &&
                                    it.turnId?.let(order::get)?.let { owner ->
                                        owner < inheritedFork
                                    } == true
                                )
                        )
            }.forEach { selected[it.mutationId] = it }
            branch ?: break
            val fork = branch.forkSequence
            if (branch.excludedTurnIds == null) {
                upper = minOf(upper, fork ?: Long.MIN_VALUE)
                if (upper == Long.MIN_VALUE) break
            }
            if (fork != null) {
                inheritedForkSequence = minOf(inheritedForkSequence ?: Long.MAX_VALUE, fork)
            }
            current = branch.parentBranchId
        }
        val undoRedoByTurn = selected.values
            .filter { it.role == FileMutationRole.UNDO || it.role == FileMutationRole.REDO }
            .mapNotNull { mutation -> mutation.turnId?.let { it to mutation.sequence } }
            .groupBy({ it.first }, { it.second })
        return selected.values.sortedWith(
            compareBy(
                {
                    if (it.role == FileMutationRole.EDIT) {
                        val lateAfterUndo = it.turnId?.let { turn ->
                            undoRedoByTurn[turn]?.any { sequence -> sequence < it.sequence } == true
                        } == true
                        if (lateAfterUndo) it.sequence else order[it.turnId] ?: it.sequence
                    } else {
                        it.sequence
                    }
                },
                { it.sequence },
            ),
        )
    }

    fun messageSequence(events: List<LedgerEvent>, branchId: String, messageId: String): Long? {
        val branches = branchDefinitions(events)
        var current: String? = branchId
        var upper = Long.MAX_VALUE
        val visited = HashSet<String>()
        while (current != null && visited.add(current)) {
            events.lastOrNull {
                it.type == MESSAGE &&
                    it.branchId == current &&
                    it.messageId == messageId &&
                    it.sequence < upper
            }?.let { return it.sequence }
            val branch = branches[current] ?: break
            upper = minOf(upper, branch.forkSequence ?: Long.MIN_VALUE)
            if (upper == Long.MIN_VALUE) break
            current = branch.parentBranchId
        }
        return null
    }

    fun messageOrder(events: List<LedgerEvent>, branchId: String): Map<String, Long> {
        val branches = branchDefinitions(events)
        val result = LinkedHashMap<String, Long>()
        var current: String? = branchId
        var upper = Long.MAX_VALUE
        val visited = HashSet<String>()
        while (current != null && visited.add(current)) {
            events.filter {
                it.type == MESSAGE &&
                    it.branchId == current &&
                    it.sequence < upper &&
                    !it.messageId.isNullOrBlank()
            }.forEach { result.putIfAbsent(it.messageId.orEmpty(), it.sequence) }
            val branch = branches[current] ?: break
            upper = minOf(upper, branch.forkSequence ?: Long.MIN_VALUE)
            if (upper == Long.MIN_VALUE) break
            current = branch.parentBranchId
        }
        return result
    }

    fun unresolvedCaptureWaits(events: List<LedgerEvent>): List<LedgerEvent> = events.filter { wait ->
        wait.type == CAPTURE_WAIT && events.none { event ->
            (event.type == CAPTURE_DONE && event.callId == wait.callId) ||
                event.mutation?.let { mutation ->
                    mutation.callId == wait.callId ||
                        (wait.transactionId != null && mutation.transactionId == wait.transactionId)
                } == true
        }
    }

    private fun branchDefinitions(events: List<LedgerEvent>): Map<String, LedgerEvent> =
        events.filter { it.type == BRANCH && it.branchId != null }
            .fold(LinkedHashMap()) { result, event ->
                result.putIfAbsent(event.branchId.orEmpty(), event)
                result
            }

    private const val BRANCH = "branch"
    private const val MESSAGE = "message"
    private const val CAPTURE_WAIT = "capture-wait"
    private const val CAPTURE_DONE = "capture-done"
}
