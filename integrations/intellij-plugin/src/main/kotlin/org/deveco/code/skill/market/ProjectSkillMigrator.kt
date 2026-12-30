package org.deveco.code.skill.market

import com.intellij.openapi.diagnostic.Logger
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One-shot migration of legacy project-level skills into `<project-root>/.deveco/skills`.
 * Migrates skill dirs and zips; a name-conflicting directory is archived as a
 * `.bak.zip` file (conflicting zips rename to `.bak.zip`/`.bak.N.zip`) — the
 * loaders only discover `SKILL.md` directories, so an archived conflict never
 * shadows the protected target under the same frontmatter name. A conflicting
 * skill that contains symbolic links is moved to a sibling backup directory
 * `skill-migration-backup/` (outside the `{skill,skills}` scan pattern) — the
 * data is fully preserved with symlinks intact, and the target stays un-shadowed.
 */
object ProjectSkillMigrator {
    private val log = Logger.getInstance(ProjectSkillMigrator::class.java)
    private const val REPORT_FILE = "skill-migration-report.md"

    enum class MigrationOutcome { MOVED, MOVED_RENAMED, SKIPPED_INVALID, SKIPPED_SAME_DIR, SKIPPED_SYMLINK, FAILED }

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
            // directory into itself is a no-op, not an error. isSameFile also
            // catches path aliases (symlinked or case-different spellings of one
            // directory) that normalize() cannot collapse; a missing target
            // simply reads as different.
            if (isSameDirectory(normalized, normalizedTarget)) {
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
            val isZip = !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) && name.endsWith(".zip", ignoreCase = true)
            val isDir = Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
            when {
                name.startsWith(".") -> items += skipped(entry, "Import staging leftover")

                Files.isSymbolicLink(entry) -> items += skipped(entry, "Symbolic link entry")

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
        val conflictPath = target.resolve(name)
        // Entry-level self-migration guard: a legacy entry that IS the target's
        // same-named entry (a junction/hardlink between the two trees) would
        // archive the target's own content and then delete it through the link.
        // The root-level check cannot see this shape — the trees differ, only
        // the entries alias — so verify per conflicting entry.
        if (Files.exists(conflictPath) && isSameDirectory(entry, conflictPath)) {
            return MigrationItem(
                name,
                entry,
                null,
                MigrationOutcome.SKIPPED_SAME_DIR,
                "Entry resolves to the existing target entry",
            )
        }
        // A conflicting directory is archived as a zip file (see class doc);
        // a conflicting zip keeps the plain rename — a file was never loadable.
        val archiveConflict = !isZip && Files.exists(conflictPath)
        val newName = resolveTargetName(target, name, isZip || archiveConflict)
        val destination = target.resolve(newName)
        return try {
            Files.createDirectories(target)
            if (archiveConflict && runCatching { containsSymbolicLink(entry) }.getOrDefault(false)) {
                // A conflicting skill with symbolic links cannot be archived as a
                // zip (the links would be silently dropped), and keeping it in
                // skills/ would shadow the protected target — the projectConfig
                // scan runs after the target scan and later reads overwrite
                // earlier ones. Move it to a sibling backup directory outside
                // the scan pattern: the data is fully preserved (directory move
                // keeps symlinks intact) and the target stays un-shadowed.
                backupSymlinkConflict(entry, name)
            } else if (archiveConflict) {
                archiveToZip(entry, destination)
                if (newName == name) {
                    MigrationItem(name, entry, destination, MigrationOutcome.MOVED, "")
                } else {
                    MigrationItem(name, entry, destination, MigrationOutcome.MOVED_RENAMED, newName)
                }
            } else {
                move(entry, destination)
                if (newName == name) {
                    MigrationItem(name, entry, destination, MigrationOutcome.MOVED, "")
                } else {
                    MigrationItem(name, entry, destination, MigrationOutcome.MOVED_RENAMED, newName)
                }
            }
        } catch (e: Exception) {
            log.warn("Skill migration failed for '$name'", e)
            MigrationItem(name, entry, destination, MigrationOutcome.FAILED, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Moves a symlink-bearing conflicting skill to a backup directory beside
     * `skills/` inside the same `.deveco/`. The backup sits in the SOURCE's
     * `.deveco` (projectConfig or worktree depending on where the skill came
     * from) — `{skill,skills}` does not match `skill-migration-backup`, so the
     * data is preserved but never loaded. The directory move keeps symlinks
     * intact. A numbered suffix avoids collision with an existing backup.
     */
    private fun backupSymlinkConflict(entry: Path, name: String): MigrationItem {
        val backupRoot = entry.parent.parent.resolve("skill-migration-backup")
        Files.createDirectories(backupRoot)
        var backup = backupRoot.resolve(name)
        var suffix = 2
        while (Files.exists(backup)) {
            backup = backupRoot.resolve("$name.$suffix")
            suffix++
        }
        move(entry, backup)
        return MigrationItem(
            name,
            entry,
            backup,
            MigrationOutcome.SKIPPED_SYMLINK,
            "moved to ${backup.fileName} (symlink conflict; data preserved, not loaded)",
        )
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

    /**
     * Fallback body: staged copy beside the destination, then delete the source.
     * A partial copy never occupies the final name — a leftover half-copied
     * directory would read as a conflict (and get archived) on the retry.
     */
    internal fun moveRecursively(source: Path, destination: Path) {
        Files.createDirectories(destination.parent)
        val staging = Files.createTempDirectory(destination.parent, ".skill-migration-staging-")
        val staged = staging.resolve(source.fileName.toString())
        try {
            copyTree(source, staged)
            Files.move(staged, destination)
        } finally {
            deleteTreeSafe(staging)
        }
        deleteTreeSafe(source)
    }

    private fun copyTree(source: Path, destination: Path) {
        Files.createDirectories(destination)
        Files.list(source).use { stream ->
            for (child in stream) {
                val childTarget = destination.resolve(child.fileName.toString())
                when {
                    // Copy the link itself, never its target: following would pull in
                    // external content and could recurse forever on a link cycle.
                    Files.isSymbolicLink(child) -> Files.copy(child, childTarget, LinkOption.NOFOLLOW_LINKS)

                    Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) -> copyTree(child, childTarget)

                    else -> Files.copy(child, childTarget, StandardCopyOption.COPY_ATTRIBUTES)
                }
            }
        }
    }

    /** Deletes without following symlinks: a link deletes as itself, its target stays untouched. */
    private fun deleteTreeSafe(root: Path) {
        if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.list(root).use { stream ->
                for (child in stream) deleteTreeSafe(child)
            }
        }
        Files.deleteIfExists(root)
    }

    /**
     * True when both paths resolve to the same directory. `Files.isSameFile` is
     * stat/file-id based, so symlink aliases and case-different spellings of one
     * directory compare equal; a missing path reads as different (it cannot be
     * "the same" as an existing one anyway).
     */
    internal fun isSameDirectory(a: Path, b: Path): Boolean {
        if (a == b) return true
        return runCatching { Files.isSameFile(a, b) }.getOrDefault(false)
    }

    /**
     * True when the tree holds at least one symbolic link (never following them:
     * a link to a link-bearing directory also counts only once the link itself
     * is detected).
     */
    private fun containsSymbolicLink(root: Path): Boolean {
        if (Files.isSymbolicLink(root)) return true
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return false
        Files.list(root).use { stream ->
            for (child in stream) {
                if (Files.isSymbolicLink(child)) return true
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && containsSymbolicLink(child)) return true
            }
        }
        return false
    }

    /**
     * Archives the incoming conflict as one zip file, then deletes the source.
     * Written to a temp sibling first and atomically renamed into place, so a
     * failed archive never leaves a half-written file under the final name.
     */
    private fun archiveToZip(source: Path, destination: Path) {
        val tmp = destination.resolveSibling(destination.fileName.toString() + ".tmp")
        try {
            ZipOutputStream(Files.newOutputStream(tmp), Charsets.UTF_8).use { zip ->
                writeZipEntries(source, source.fileName.toString(), zip)
            }
            try {
                Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp, destination)
            }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        }
        deleteTreeSafe(source)
    }

    /**
     * Writes the directory as `<root>/…` entries. A symbolic link cannot be
     * stored in a zip: abort the whole archive instead of silently dropping
     * it — the caller keeps the source and reports FAILED.
     */
    private fun writeZipEntries(dir: Path, prefix: String, zip: ZipOutputStream) {
        zip.putNextEntry(ZipEntry("$prefix/"))
        zip.closeEntry()
        Files.list(dir).use { stream ->
            for (child in stream) {
                val childName = "$prefix/${child.fileName}"
                when {
                    Files.isSymbolicLink(
                        child,
                    ) -> throw java.io.IOException("symbolic link at $child cannot be archived")

                    Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) -> writeZipEntries(child, childName, zip)

                    else -> {
                        val entry = ZipEntry(childName)
                        entry.time = Files.getLastModifiedTime(child).toMillis()
                        zip.putNextEntry(entry)
                        Files.newInputStream(child).use { input -> input.transferTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
        }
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
            it.outcome == MigrationOutcome.MOVED_RENAMED ||
                it.outcome == MigrationOutcome.SKIPPED_SYMLINK ||
                it.outcome == MigrationOutcome.FAILED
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

                    MigrationOutcome.SKIPPED_SYMLINK ->
                        "「${item.name}」技能含符号链接，已备份至 ${item.target ?: item.detail}（数据完整保留，不参与技能加载；恢复时复制回 skills/ 即可）"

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
