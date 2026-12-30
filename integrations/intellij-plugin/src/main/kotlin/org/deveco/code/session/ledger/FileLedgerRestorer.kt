package org.deveco.code.session.ledger

import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

internal object FileLedgerRestorer {
    fun apply(action: LedgerRestoreAction, store: FileLedgerStore) {
        val current = store.snapshot(action.path) ?: throw LedgerRestoreConflict(action.pathRaw)
        if (current.versionId != action.expectedVersionId) throw LedgerRestoreConflict(action.pathRaw)
        writeVersion(action.path, action.targetVersionId, store)
    }

    fun compensate(applied: List<AppliedLedgerRestore>, store: FileLedgerStore): List<String> {
        val failed = ArrayList<String>()
        for (item in applied) {
            val result = runCatching {
                apply(
                    LedgerRestoreAction(
                        pathRaw = item.pathRaw,
                        path = item.path,
                        expectedVersionId = item.afterVersionId,
                        targetVersionId = item.beforeVersionId,
                    ),
                    store,
                )
            }
            if (result.isFailure) failed += item.pathRaw
        }
        return failed
    }

    private fun writeVersion(path: Path, versionId: String, store: FileLedgerStore) {
        if (versionId == MISSING_FILE_VERSION) {
            Files.deleteIfExists(path)
            return
        }
        val version = store.readVersion(versionId)
        val bytes = version.bytes ?: throw IllegalStateException("Missing file version $versionId")
        Files.createDirectories(path.parent)
        val temporary = path.resolveSibling(".${path.fileName}.deveco-${UUID.randomUUID()}.tmp")
        try {
            FileChannel.open(
                temporary,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                var buffer = java.nio.ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(
                    temporary,
                    path,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
