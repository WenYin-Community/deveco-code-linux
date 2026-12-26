package org.deveco.code.session.ledger

import com.google.gson.Gson
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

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

internal data class CaptureNoticeRecord(val pathRaw: String = "", val reason: String = "")

internal data class CaptureJournalEvent(
    val version: Int = 0,
    val type: String = "",
    val captureId: String? = null,
    val sessionId: String? = null,
    val messageId: String? = null,
    val callId: String? = null,
    val adapter: String? = null,
    val files: List<CaptureFileRecord>? = null,
    val notices: List<CaptureNoticeRecord>? = null,
)

internal data class ExternalFileCapture(
    val captureId: String,
    val messageId: String?,
    val callId: String?,
    val adapter: String,
    val files: List<CaptureFileRecord>,
    val notices: List<FileLedgerNotice>,
    val committed: Boolean,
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
    fun incomplete(sessionId: String): List<FileLedgerNotice>
}

internal object FileCaptureJournal : FileCaptureSource {
    private val gson = Gson()

    override fun protocol(): FileCaptureProtocol = FileCaptureProtocol(
        version = 1,
        captureEnabled = false,
        known = true,
        reachable = true,
    )

    override fun all(sessionId: String): List<ExternalFileCapture> {
        val sessionDirectory = sessionDirectory(sessionId)
        val events = readEvents(sessionDirectory)
        val pending = events.filter { it.type == "pending" }.associateBy { it.captureId }
        return pending.values.mapNotNull { started ->
            external(
                sessionDirectory,
                events,
                started,
                events.lastOrNull {
                    it.type == "committed" && it.captureId == started.captureId
                },
            )
        }
    }

    override fun find(sessionId: String, callId: String): ExternalFileCapture? =
        all(sessionId).lastOrNull { it.callId == callId }

    override fun incomplete(sessionId: String): List<FileLedgerNotice> =
        incomplete(readEvents(sessionDirectory(sessionId)))

    override fun readVersion(sessionId: String, versionId: String): ByteArray? = runCatching {
        val directory = sessionDirectory(sessionId).resolve("versions")
        Files.readAllBytes(directory.resolve(versionId))
    }.getOrNull()

    private fun readEvents(sessionDirectory: Path): List<CaptureJournalEvent> {
        val journal = sessionDirectory.resolve("capture.jsonl")
        if (!Files.isRegularFile(journal)) return emptyList()
        return runCatching {
            Files.readAllLines(journal, StandardCharsets.UTF_8).mapNotNull { line ->
                if (line.isBlank()) {
                    null
                } else {
                    runCatching {
                        gson.fromJson(line, CaptureJournalEvent::class.java)
                    }.getOrNull()
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun external(
        sessionDirectory: Path,
        events: List<CaptureJournalEvent>,
        pending: CaptureJournalEvent,
        committed: CaptureJournalEvent?,
    ): ExternalFileCapture? {
        val captureId = pending.captureId ?: return null
        return ExternalFileCapture(
            captureId = captureId,
            messageId = pending.messageId,
            callId = pending.callId,
            adapter = pending.adapter ?: "unknown",
            files = committed?.files ?: pending.files.orEmpty(),
            notices = (pending.notices.orEmpty() + committed?.notices.orEmpty()).mapNotNull(::notice).distinct(),
            committed = committed != null,
        )
    }

    private fun incomplete(events: List<CaptureJournalEvent>): List<FileLedgerNotice> {
        val committed = events.filter { it.type == "committed" }.mapNotNull { it.captureId }.toSet()
        return events.filter { it.type == "pending" && it.captureId !in committed }.flatMap { pending ->
            val paths = pending.files.orEmpty().map {
                it.pathRaw
            }.ifEmpty { listOf(pending.adapter ?: pending.callId.orEmpty()) }
            paths.map { FileLedgerNotice(it, FileLedgerNoticeReason.CAPTURE_INCOMPLETE) }
        }
    }

    private fun sessionDirectory(sessionId: String): Path = FileCaptureRoot.resolve()
        .resolve("sessions")
        .resolve(sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_"))

    private fun notice(record: CaptureNoticeRecord): FileLedgerNotice? {
        val reason = when (record.reason) {
            "FILE_TOO_LARGE" -> FileLedgerNoticeReason.FILE_TOO_LARGE
            "SESSION_QUOTA" -> FileLedgerNoticeReason.SESSION_QUOTA
            "UNSAFE_PATH" -> FileLedgerNoticeReason.UNSAFE_PATH
            "IO_FAILURE" -> FileLedgerNoticeReason.IO_FAILURE
            else -> return null
        }
        return FileLedgerNotice(record.pathRaw, reason)
    }
}
