package org.deveco.code.session.ledger

/**
 * Reads capture receipts and immutable versions through the backend HTTP API.
 * The plugin never assumes the backend store lives on a shared local path.
 */
internal class HttpFileCaptureSource(
    private val protocol: () -> FileCaptureProtocol,
    private val receipts: (String) -> List<ExternalFileCapture>,
    private val version: (String, String) -> ByteArray?,
) : FileCaptureSource {
    override fun protocol(): FileCaptureProtocol = protocol.invoke()

    override fun all(sessionId: String): List<ExternalFileCapture> =
        receipts(sessionId)

    override fun find(sessionId: String, callId: String): ExternalFileCapture? =
        all(sessionId).lastOrNull { it.callId == callId }

    override fun readVersion(sessionId: String, versionId: String): ByteArray? =
        version(sessionId, versionId)

    override fun incomplete(sessionId: String): List<FileLedgerNotice> =
        receipts(sessionId).filterNot { it.committed }.flatMap { capture ->
            capture.files
                .map { FileLedgerNotice(it.pathRaw, FileLedgerNoticeReason.CAPTURE_INCOMPLETE) }
                .ifEmpty {
                    listOf(
                        FileLedgerNotice(
                            capture.adapter.ifBlank { capture.callId.orEmpty() },
                            FileLedgerNoticeReason.CAPTURE_INCOMPLETE,
                        ),
                    )
                }
        }

}
