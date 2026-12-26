package org.deveco.code.session.ledger

import java.nio.file.Path

internal fun resolveLedgerPath(raw: String, workingDirectory: Path?): Path? = runCatching {
    val path = Path.of(raw)
    val resolved = if (path.isAbsolute || workingDirectory == null) path else workingDirectory.resolve(path)
    resolved.toAbsolutePath().normalize()
}.getOrNull()

internal fun ledgerIntendedOperation(before: String, after: String?): FileCaptureOperation = when {
    before == MISSING_FILE_VERSION -> FileCaptureOperation.ADD
    after == MISSING_FILE_VERSION -> FileCaptureOperation.DELETE
    else -> FileCaptureOperation.UPDATE
}

internal fun ledgerOperationBetween(before: String, after: String): FileCaptureOperation = when {
    before == MISSING_FILE_VERSION && after != MISSING_FILE_VERSION -> FileCaptureOperation.ADD
    before != MISSING_FILE_VERSION && after == MISSING_FILE_VERSION -> FileCaptureOperation.DELETE
    else -> FileCaptureOperation.UPDATE
}

internal data class PendingEditCapture(
    val pending: PendingFileRecord? = null,
    val notice: FileLedgerNotice? = null,
)

internal fun ledgerNotice(pathRaw: String, reason: FileLedgerNoticeReason) = FileLedgerNotice(pathRaw, reason)
