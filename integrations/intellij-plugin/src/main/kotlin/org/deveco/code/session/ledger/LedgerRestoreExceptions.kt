package org.deveco.code.session.ledger

internal open class LedgerRestoreException(message: String) : IllegalStateException(message)

internal class LedgerRestoreConflict(val pathRaw: String) :
    LedgerRestoreException("The recorded file history conflicts at $pathRaw")

internal class LedgerCompensationException(
    val paths: List<String>,
    cause: Throwable,
) : LedgerRestoreException("Could not compensate ledger restore for ${paths.joinToString()}") {
    init {
        initCause(cause)
    }
}
