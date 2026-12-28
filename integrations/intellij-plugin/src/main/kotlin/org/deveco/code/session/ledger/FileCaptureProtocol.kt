package org.deveco.code.session.ledger

internal data class CaptureFileRecord(
    val pathRaw: String = "",
    val resolvedPath: String? = null,
    val previousPathRaw: String? = null,
    val resolvedPreviousPath: String? = null,
    val beforeVersionId: String? = null,
    val previousBeforeVersionId: String? = null,
    val intendedOperation: String? = null,
    val operation: String? = null,
    val afterVersionId: String? = null,
    val targetBeforeVersionId: String? = null,
)

internal data class ExternalFileCapture @JvmOverloads constructor(
    val captureId: String,
    val messageId: String?,
    val callId: String?,
    val adapter: String,
    val files: List<CaptureFileRecord>,
    val notices: List<FileLedgerNotice>,
    val committed: Boolean,
    val timestamp: Long? = null,
)

internal data class FileCaptureProtocol(
    val version: Int = 0,
    val captureEnabled: Boolean = false,
    val known: Boolean = false,
    val reachable: Boolean = false,
) {
    companion object {
        fun fromCapabilities(version: Int, enabled: Boolean): FileCaptureProtocol {
            val supported = version == 1
            return FileCaptureProtocol(
                version = version,
                captureEnabled = supported && enabled,
                known = supported,
                reachable = true,
            )
        }
    }
}

internal interface FileCaptureSource {
    fun protocol(): FileCaptureProtocol
    fun find(sessionId: String, callId: String): ExternalFileCapture?
    fun all(sessionId: String): List<ExternalFileCapture>
    fun readVersion(sessionId: String, versionId: String): ByteArray?
}
