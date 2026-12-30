package org.deveco.code.session.ledger

internal val EXECUTION_CAPTURE_ADAPTERS = setOf(
    "edit",
    "write",
    "apply_patch",
    "create_new_file",
    "replace_text_in_file",
    FileChangeLedger.SHELL_CAPTURE_ADAPTER,
)

internal data class FileLedgerLimits(
    val maxFileBytes: Long = 2L * 1024 * 1024,
    val sessionQuotaBytes: Long = 50L * 1024 * 1024,
    val retentionMillis: Long = 30L * 24 * 60 * 60 * 1000,
) {
    companion object {
        fun configured(): FileLedgerLimits = FileLedgerLimits(
            maxFileBytes = longProperty("deveco.fileLedger.maxFileBytes", DEFAULT_FILE_BYTES),
            sessionQuotaBytes = longProperty("deveco.fileLedger.sessionQuotaBytes", DEFAULT_QUOTA_BYTES),
            retentionMillis = longProperty("deveco.fileLedger.retentionMillis", DEFAULT_RETENTION_MILLIS),
        )

        private fun longProperty(name: String, fallback: Long): Long =
            System.getProperty(name)?.toLongOrNull()?.takeIf { it > 0L } ?: fallback

        private const val DEFAULT_FILE_BYTES = 2L * 1024 * 1024
        private const val DEFAULT_QUOTA_BYTES = 50L * 1024 * 1024
        private const val DEFAULT_RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
    }
}
