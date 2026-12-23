package org.deveco.code.skill.market

import com.intellij.openapi.diagnostic.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * One-shot migration of legacy project-level skills into `<project-root>/.deveco/skills`.
 * Migrates skill dirs and zips; conflicts rename the migrated item (.bak/.bak.zip/.bak.N).
 */
object ProjectSkillMigrator {
    private val log = Logger.getInstance(ProjectSkillMigrator::class.java)
    private const val REPORT_FILE = "skill-migration-report.md"

    enum class MigrationOutcome { MOVED, MOVED_RENAMED, SKIPPED_INVALID, SKIPPED_SAME_DIR, FAILED }

    data class MigrationItem(
        val name: String,
        val source: Path,
        val target: Path?,
        val outcome: MigrationOutcome,
        val detail: String,
    )

    data class MigrationReport(
        val items: List<MigrationItem>,
        /** Non-null only when conflicts or failures occurred (design D9). */
        val reportFile: Path?,
        val allSucceeded: Boolean,
    )

    fun migrate(sources: List<Path>, target: Path): MigrationReport {
        val items = mutableListOf<MigrationItem>()
        val normalizedTarget = target.toAbsolutePath().normalize()
        for (source in sources) {
            val normalized = source.toAbsolutePath().normalize()
            // CLI mode: projectConfig IS <worktree>/.deveco — moving a
            // directory into itself is a no-op, not an error.
            if (normalized == normalizedTarget) {
                items +=
                    MigrationItem(
                        normalized.fileName.toString(),
                        normalized,
                        null,
                        MigrationOutcome.SKIPPED_SAME_DIR,
                        "Source equals the target directory",
                    )
                continue
            }
            if (!Files.isDirectory(normalized)) continue
            items += migrateSource(normalized, normalizedTarget)
        }
        val reportFile = writeReport(normalizedTarget, items)
        return MigrationReport(items, reportFile, items.none { it.outcome == MigrationOutcome.FAILED })
    }

    private fun migrateSource(source: Path, target: Path): List<MigrationItem> {
        val entries = try {
            Files.list(source).use { stream -> stream.sorted().toList() }
        } catch (e: Exception) {
            log.warn("Skill migration could not list ${source.fileName}", e)
            return listOf(
                MigrationItem(
                    source.fileName.toString(),
                    source,
                    null,
                    MigrationOutcome.FAILED,
                    e.message ?: e.javaClass.simpleName,
                ),
            )
        }
        val items = mutableListOf<MigrationItem>()
        for (entry in entries) {
            val name = entry.fileName.toString()
            val isZip = !Files.isDirectory(entry) && name.endsWith(".zip", ignoreCase = true)
            val isDir = Files.isDirectory(entry)
            when {
                name.startsWith(".") -> items += skipped(entry, "Import staging leftover")

                isDir && !Files.isRegularFile(entry.resolve("SKILL.md")) ->
                    items += skipped(entry, "Directory without SKILL.md")

                !isDir && !isZip -> items += skipped(entry, "Not a skill directory or .zip")

                else -> items += moveEntry(entry, target, isZip)
            }
        }
        return items
    }

    private fun moveEntry(entry: Path, target: Path, isZip: Boolean): MigrationItem {
        val name = entry.fileName.toString()
        val newName = resolveTargetName(target, name, isZip)
        val destination = target.resolve(newName)
        return try {
            Files.createDirectories(target)
            move(entry, destination)
            if (newName == name) {
                MigrationItem(name, entry, destination, MigrationOutcome.MOVED, "")
            } else {
                MigrationItem(name, entry, destination, MigrationOutcome.MOVED_RENAMED, newName)
            }
        } catch (e: Exception) {
            log.warn("Skill migration failed for '$name'", e)
            MigrationItem(name, entry, destination, MigrationOutcome.FAILED, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Move with a cross-volume fallback: Files.move is not recursive, so a
     * non-empty directory across volumes falls back to copy-tree + delete.
     */
    internal fun move(source: Path, destination: Path) {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            try {
                Files.move(source, destination)
            } catch (_: java.nio.file.DirectoryNotEmptyException) {
                moveRecursively(source, destination)
            }
        }
    }

    /** Fallback body: copy the tree, then delete the source. */
    internal fun moveRecursively(source: Path, destination: Path) {
        copyTree(source, destination)
        deleteTree(source)
    }

    private fun copyTree(source: Path, destination: Path) {
        Files.createDirectories(destination)
        Files.list(source).use { stream ->
            for (child in stream) {
                val target = destination.resolve(child.fileName.toString())
                if (Files.isDirectory(child)) copyTree(child, target) else Files.copy(child, target)
            }
        }
    }

    private fun deleteTree(root: Path) {
        if (Files.isDirectory(root)) {
            Files.list(root).use { stream ->
                for (child in stream) deleteTree(child)
            }
        }
        Files.deleteIfExists(root)
    }

    /** Conflict rule: rename the migrated item; never touch target contents. */
    private fun resolveTargetName(target: Path, name: String, isZip: Boolean): String {
        if (!Files.exists(target.resolve(name))) return name
        val base = if (isZip) name.removeSuffix(".zip") else name
        val suffix = if (isZip) ".zip" else ""
        var candidate = "$base.bak$suffix"
        var n = 2
        while (Files.exists(target.resolve(candidate))) {
            candidate = "$base.bak.$n$suffix"
            n++
        }
        return candidate
    }

    private fun skipped(entry: Path, reason: String): MigrationItem =
        MigrationItem(entry.fileName.toString(), entry, null, MigrationOutcome.SKIPPED_INVALID, reason)

    /** D9: no file on a clean pass; otherwise a short notice, appended on re-runs. */
    private fun writeReport(target: Path, items: List<MigrationItem>): Path? {
        val notable = items.filter {
            it.outcome == MigrationOutcome.MOVED_RENAMED || it.outcome == MigrationOutcome.FAILED
        }
        if (notable.isEmpty()) return null
        return try {
            Files.createDirectories(target)
            val file = target.resolve(REPORT_FILE)
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
            val lines = mutableListOf<String>()
            if (!Files.exists(file)) lines += "迁移冲突提示："
            lines += "---- $stamp ----"
            for (item in notable) {
                lines += when (item.outcome) {
                    MigrationOutcome.MOVED_RENAMED -> "「${item.name}」技能迁移冲突，已改名为 ${item.detail} 迁入"
                    else -> "「${item.name}」技能迁移失败：${item.detail}"
                }
            }
            if (Files.exists(file)) {
                Files.writeString(
                    file,
                    (System.lineSeparator() + lines.joinToString(System.lineSeparator())),
                    Charsets.UTF_8,
                    java.nio.file.StandardOpenOption.APPEND,
                )
            } else {
                Files.writeString(file, lines.joinToString(System.lineSeparator()), Charsets.UTF_8)
            }
            file
        } catch (e: Exception) {
            log.warn("Skill migration report could not be written", e)
            null
        }
    }
}
