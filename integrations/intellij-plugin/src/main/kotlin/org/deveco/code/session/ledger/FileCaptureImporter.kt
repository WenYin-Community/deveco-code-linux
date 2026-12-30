package org.deveco.code.session.ledger

import java.nio.file.Path
import java.util.UUID

internal data class CaptureImportResult(
    val imported: Boolean,
    val notices: List<FileLedgerNotice>,
    val retryable: Boolean = true,
    val importedPaths: List<String> = emptyList(),
)

internal class FileCaptureImporter(
    private val store: FileLedgerStore,
    private val sessionId: String,
    private val workingDirectory: Path?,
    private val nextSequence: () -> Long,
    private val previousMutation: (String?, String) -> String?,
) {
    fun importCommitted(
        capture: ExternalFileCapture,
        turnId: String?,
        branchId: String,
        notices: List<FileLedgerNotice>,
        prefetchedFailures: Map<String, FileLedgerNoticeReason> = emptyMap(),
    ): CaptureImportResult {
        val combined = (notices + capture.notices).distinct().toMutableList()
        if (!capture.committed) {
            combined += capture.files.map {
                FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE)
            }
            return CaptureImportResult(imported = false, notices = combined.distinct())
        }
        val events = store.readEvents()
        if (events.any { it.mutation?.transactionId == capture.captureId }) {
            return CaptureImportResult(imported = true, notices = combined.distinct())
        }
        val requiredVersions = LinkedHashMap<String, Boolean>()
        for (file in capture.files) {
            requiredVersions.putIfAbsent(
                file.beforeVersionId.orEmpty(),
                isRequiredVersionValid(file.beforeVersionId),
            )
            requiredVersions.putIfAbsent(
                file.afterVersionId.orEmpty(),
                isRequiredVersionValid(file.afterVersionId),
            )
            file.targetBeforeVersionId?.let { versionId ->
                requiredVersions.putIfAbsent(versionId, isOptionalVersionValid(versionId))
            }
        }
        val storedVersions = requiredVersions
            .filter { (versionId, structurallyValid) -> structurallyValid && versionId != MISSING_FILE_VERSION }
            .keys
            .associateWith { versionId ->
                val local = store.readVersionLocal(versionId)
                val failure = local.unavailableReason ?: prefetchedFailures[versionId]?.takeIf { !local.exists }
                if (failure == null ||
                    failure == local.unavailableReason
                ) {
                    local
                } else {
                    local.copy(unavailableReason = failure)
                }
            }
        val quotaVersions = storedVersions
            .filterValues { it.unavailableReason == FileLedgerNoticeReason.SESSION_QUOTA }
            .keys
        if (quotaVersions.isNotEmpty()) {
            combined += capture.files.filter { file ->
                listOfNotNull(file.beforeVersionId, file.afterVersionId, file.targetBeforeVersionId)
                    .any(quotaVersions::contains)
            }.map {
                FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.SESSION_QUOTA)
            }
            return CaptureImportResult(
                imported = false,
                notices = combined.distinct(),
                retryable = false,
            )
        }
        val invalidVersions = requiredVersions.filter { (versionId, structurallyValid) ->
            !structurallyValid || storedVersions[versionId]?.exists == false
        }.keys
        if (invalidVersions.isNotEmpty()) {
            combined += capture.files.map {
                FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE)
            }
            return CaptureImportResult(imported = false, notices = combined.distinct())
        }

        val firstSequence = nextSequence()
        val heads = HashMap<String, String>()
        val mutations = capture.files.mapIndexed { index, file ->
            val pathKey = ledgerPathKey(file.pathRaw, workingDirectory)
            val mutation = FileMutationRecord(
                mutationId = UUID.randomUUID().toString(),
                transactionId = capture.captureId,
                sessionId = sessionId,
                branchId = branchId,
                messageId = capture.messageId,
                turnId = turnId,
                callId = capture.callId,
                sequence = firstSequence + index,
                pathRaw = file.pathRaw,
                previousPathRaw = file.previousPathRaw,
                targetBeforeVersionId = file.targetBeforeVersionId,
                operation = operationOf(file.operation),
                beforeVersionId = file.beforeVersionId.orEmpty(),
                afterVersionId = file.afterVersionId.orEmpty(),
                previousMutationId = heads[pathKey] ?: previousMutation(branchId, file.pathRaw),
                captureAdapter = capture.adapter.ifBlank { "unknown" },
                state = FileMutationState.COMMITTED,
            )
            heads[pathKey] = mutation.mutationId
            file.previousPathRaw?.let { heads[ledgerPathKey(it, workingDirectory)] = mutation.mutationId }
            mutation
        }
        store.appendAll(mutations.map { LedgerEvent(type = MUTATION_EVENT, mutation = it) })
        val importedPaths = capture.files.flatMap { file ->
            listOfNotNull(
                file.resolvedPath?.takeIf { it.isNotBlank() } ?: file.pathRaw.takeIf { it.isNotBlank() },
                file.resolvedPreviousPath?.takeIf { it.isNotBlank() }
                    ?: file.previousPathRaw?.takeIf { it.isNotBlank() },
            )
        }.distinct()
        return CaptureImportResult(
            imported = true,
            notices = combined.distinct(),
            importedPaths = importedPaths,
        )
    }

    private fun isRequiredVersionValid(versionId: String?): Boolean =
        versionId == MISSING_FILE_VERSION || isOptionalVersionValid(versionId)

    private fun isOptionalVersionValid(versionId: String?): Boolean = versionId != null &&
        versionId.isNotBlank() &&
        (versionId == MISSING_FILE_VERSION || VERSION_ID.matches(versionId))

    private fun operationOf(value: String?): FileCaptureOperation = when (value) {
        "ADD" -> FileCaptureOperation.ADD
        "DELETE" -> FileCaptureOperation.DELETE
        "MOVE" -> FileCaptureOperation.MOVE
        else -> FileCaptureOperation.UPDATE
    }

    private companion object {
        const val MUTATION_EVENT = "mutation"
        val VERSION_ID = Regex("^[a-f0-9]{64}$")
    }
}
