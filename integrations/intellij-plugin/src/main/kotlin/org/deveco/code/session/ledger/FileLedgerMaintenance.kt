package org.deveco.code.session.ledger

import com.intellij.openapi.project.Project
import org.deveco.code.util.PluginStateFiles
import java.nio.file.Files
import java.nio.file.Path

internal object FileLedgerMaintenance {
    fun deleteSession(project: Project, sessionId: String) {
        val directory = FileChangeLedger.sessionDirectory(project, sessionId)
        runCatching {
            if (!Files.exists(directory)) return
            Files.walk(directory).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    fun retainedSessionIds(): Set<String> = buildSet {
        PluginStateFiles.projectPaths("file-ledger").forEach { root ->
            Files.list(root).use { entries ->
                entries.filter(Files::isDirectory)
                    .map { it.fileName.toString() }
                    .forEach { add(it) }
            }
        }
    }

    fun cleanup(root: Path, activeSessionIds: Set<String>, limits: FileLedgerLimits, now: Long) {
        if (!Files.isDirectory(root)) return
        val active = activeSessionIds.mapTo(HashSet()) { it.replace(Regex("[^A-Za-z0-9._-]"), "_") }
        Files.list(root).use { entries ->
            entries.filter(Files::isDirectory).forEach { directory ->
                if (directory.fileName.toString() in active) return@forEach
                if (lastModified(directory, now) >= now - limits.retentionMillis) return@forEach
                val store = FileLedgerStore(directory, limits.maxFileBytes, limits.sessionQuotaBytes)
                val events = runCatching(store::readEvents).getOrDefault(emptyList())
                if (hasIncomplete(events)) return@forEach
                runCatching {
                    Files.walk(directory).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                    }
                }
            }
        }
    }

    private fun hasIncomplete(events: List<LedgerEvent>): Boolean {
        val unresolvedWaits = LedgerEventTopology.unresolvedCaptureWaits(events)
        return events.filter {
            it.type == "pending" ||
                it.type == "capture-wait" ||
                it.type == "message-restore-operation"
        }.any { pending ->
            if (pending.type == "capture-wait") return@any pending in unresolvedWaits
            if (pending.type == "message-restore-operation") {
                return@any events.none {
                    it.type == "message-restore-operation-done" &&
                        it.transactionId == pending.transactionId
                }
            }
            pending.pending.orEmpty().any { file ->
                events.none { event ->
                    val mutation = event.mutation ?: return@none false
                    mutation.transactionId == pending.transactionId && mutation.pathRaw == file.pathRaw
                }
            }
        }
    }

    private fun lastModified(directory: Path, fallback: Long): Long = runCatching {
        Files.walk(directory).use { paths ->
            paths.filter(Files::isRegularFile)
                .mapToLong { Files.getLastModifiedTime(it).toMillis() }
                .max()
                .orElse(fallback)
        }
    }.getOrDefault(fallback)
}
