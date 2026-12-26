package org.deveco.code.session.ledger

internal data class LedgerMutationContinuity(
    val brokenPaths: Set<String>,
    val brokenMutationIds: Set<String>,
    val before: Map<String, LedgerMutationState>,
)

internal fun ledgerMutationContinuity(
    mutations: List<FileMutationRecord>,
    workingDirectory: java.nio.file.Path?,
): LedgerMutationContinuity {
    val state = LinkedHashMap<String, String>()
    val before = LinkedHashMap<String, LedgerMutationState>()
    val brokenPaths = LinkedHashSet<String>()
    val brokenMutationIds = HashSet<String>()

    fun initialize(path: String, pathRaw: String, versionId: String) {
        if (path !in before) {
            before[path] = LedgerMutationState(pathRaw, versionId)
            state[path] = versionId
        }
    }

    for (mutation in mutations) {
        val destination = ledgerPathKey(mutation.pathRaw, workingDirectory)
        // An explicit message restore is a recorded branch anchor. Its before
        // version belongs to the parent state and may not be in this branch's
        // inherited prefix after excluded turns are removed.
        if (mutation.role == FileMutationRole.MESSAGE_RESTORE) {
            initialize(destination, mutation.pathRaw, mutation.beforeVersionId)
            state[destination] = mutation.afterVersionId
            brokenPaths.remove(destination)
            continue
        }
        if (mutation.operation == FileCaptureOperation.MOVE) {
            val sourceRaw = mutation.previousPathRaw
            val source = sourceRaw?.let { ledgerPathKey(it, workingDirectory) }
            source?.let { initialize(it, sourceRaw.orEmpty(), mutation.beforeVersionId) }
            val sourceMismatch = source != null && state[source] != mutation.beforeVersionId
            val originalTarget = mutation.targetBeforeVersionId ?: MISSING_FILE_VERSION
            initialize(destination, mutation.pathRaw, originalTarget)
            val targetMismatch = state[destination] != originalTarget
            if (sourceMismatch || targetMismatch || source in brokenPaths || destination in brokenPaths) {
                brokenPaths += destination
                source?.let(brokenPaths::add)
                brokenMutationIds += mutation.mutationId
            }
            source?.let { state[it] = MISSING_FILE_VERSION }
            state[destination] = mutation.afterVersionId
        } else {
            initialize(destination, mutation.pathRaw, mutation.beforeVersionId)
            val mismatch = state[destination] != mutation.beforeVersionId
            if (destination in brokenPaths || mismatch) {
                brokenPaths += destination
                brokenMutationIds += mutation.mutationId
            }
            state[destination] = mutation.afterVersionId
        }
    }
    return LedgerMutationContinuity(brokenPaths, brokenMutationIds, before)
}

internal data class LedgerMutationState(
    val pathRaw: String,
    val versionId: String,
)
