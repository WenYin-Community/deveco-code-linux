package org.deveco.code.session.ledger

import org.deveco.code.session.panel.ChangeEntry
import java.nio.file.Path

internal const val MISSING_FILE_VERSION = "missing"
internal const val MAIN_BRANCH = "main"
internal const val TYPE_BRANCH = "branch"
internal const val TYPE_ACTIVE_BRANCH = "active-branch"
internal const val TYPE_MESSAGE = "message"
internal const val TYPE_PENDING = "pending"
internal const val TYPE_CAPTURE_WAIT = "capture-wait"
internal const val TYPE_CAPTURE_DONE = "capture-done"
internal const val TYPE_TURN_BINDING = "turn-binding"
internal const val TYPE_MESSAGE_OPERATION = "message-restore-operation"
internal const val TYPE_MESSAGE_OPERATION_DONE = "message-restore-operation-done"
internal const val TYPE_TURN_SETTLED = "turn-settled"
internal const val TYPE_MUTATION = "mutation"

internal enum class FileCaptureOperation {
    ADD,
    UPDATE,
    DELETE,
    MOVE,
}

internal enum class FileMutationRole {
    EDIT,
    UNDO,
    REDO,
    MESSAGE_RESTORE,
    MESSAGE_ROLLBACK,
}

internal enum class FileMutationState {
    PENDING,
    COMMITTED,
    COMPENSATED,
}

internal data class FileMutationRecord(
    val mutationId: String,
    val transactionId: String,
    val sessionId: String,
    val branchId: String,
    val messageId: String?,
    val turnId: String?,
    val callId: String?,
    val sequence: Long,
    val pathRaw: String,
    val previousPathRaw: String? = null,
    val targetBeforeVersionId: String? = null,
    val operation: FileCaptureOperation,
    val beforeVersionId: String,
    val afterVersionId: String,
    val previousMutationId: String? = null,
    val captureAdapter: String,
    val state: FileMutationState,
    val role: FileMutationRole = FileMutationRole.EDIT,
)

internal data class PendingFileRecord(
    val pathRaw: String,
    val resolvedPath: String,
    val previousPathRaw: String? = null,
    val resolvedPreviousPath: String? = null,
    val beforeVersionId: String,
    val previousBeforeVersionId: String? = null,
    val afterVersionId: String? = null,
    val intendedOperation: FileCaptureOperation? = null,
)

internal enum class FileLedgerNoticeReason {
    FILE_TOO_LARGE,
    SESSION_QUOTA,
    UNSAFE_PATH,
    IO_FAILURE,
    CAPTURE_INCOMPLETE,
}

internal data class FileLedgerNotice(val pathRaw: String, val reason: FileLedgerNoticeReason)

internal data class LedgerBranch(
    val branchId: String,
    val parentBranchId: String? = null,
    val forkSequence: Long? = null,
)

internal data class LedgerRestoreAction(
    val pathRaw: String,
    val path: Path,
    val expectedVersionId: String,
    val targetVersionId: String,
)

internal data class LedgerRestorePlan(
    val branchId: String,
    val turnId: String? = null,
    val messageId: String? = null,
    val actions: List<LedgerRestoreAction>,
    val blocked: Map<String, LedgerRestoreBlock> = emptyMap(),
)

internal sealed interface LedgerRestoreBlock {
    data class Conflict(val displayPath: String) : LedgerRestoreBlock
    data class LaterTurnConflict(val displayPath: String) : LedgerRestoreBlock
    data class Unsupported(val displayPath: String) : LedgerRestoreBlock
    data class Discontinuous(val displayPath: String) : LedgerRestoreBlock
}

internal data class LedgerRestoreReceipt(val transactionId: String, val applied: List<AppliedLedgerRestore>)

internal data class AppliedLedgerRestore(
    val pathRaw: String,
    val path: Path,
    val beforeVersionId: String,
    val afterVersionId: String,
    val operation: FileCaptureOperation,
)

internal data class MessageRestoreItem(val pathRaw: String, val disposition: MessageRestoreDisposition)

internal enum class MessageRestoreDisposition {
    RESTORE,
    DELETE,
    RECREATE,
    UNCHANGED,
    KEEP_CURRENT,
    UNSUPPORTED,
}

internal data class MessageRestorePlan(
    val parentBranchId: String,
    val messageId: String,
    val forkSequence: Long,
    val excludedTurnIds: Set<String> = emptySet(),
    val actions: List<LedgerRestoreAction>,
    val items: List<MessageRestoreItem>,
)

internal data class TurnLedgerView(
    val changes: List<ChangeEntry>,
    val undone: Boolean?,
    val ledgerBacked: Boolean,
)
