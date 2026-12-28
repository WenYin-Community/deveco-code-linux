package org.deveco.code.session.ledger

internal class TestFileCaptureSource(
    var protocolValue: FileCaptureProtocol = FileCaptureProtocol(
        version = 1,
        captureEnabled = false,
        known = true,
        reachable = true,
    ),
) : FileCaptureSource {
    var captures: List<ExternalFileCapture> = emptyList()
    val versions = HashMap<String, ByteArray>()

    override fun protocol(): FileCaptureProtocol = protocolValue

    override fun find(sessionId: String, callId: String): ExternalFileCapture? =
        captures.lastOrNull { it.callId == callId }

    override fun all(sessionId: String): List<ExternalFileCapture> = captures

    override fun readVersion(sessionId: String, versionId: String): ByteArray? = versions[versionId]
}
