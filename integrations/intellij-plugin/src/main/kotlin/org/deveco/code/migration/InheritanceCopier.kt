package org.deveco.code.migration

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * File-level copy engine for cross-version inheritance: stage everything under
 * `<targetRoot>/.inherit-staging`, validate the staged DB, then move items into
 * place. The source root is only ever read.
 *
 * Move ordering is load-bearing: the session DB trio moves LAST, and the main
 * DB lands after its sidecars. A crash or failure before the main DB lands
 * leaves the target without a session-carrying DB, which the target-empty
 * guard reads as "still fresh" — the next launch re-runs inheritance and
 * self-heals instead of stranding a half-populated root (a main DB landed
 * alone would strand its un-checkpointed WAL behind a terminal
 * skipped-nonempty marker).
 *
 * The DB trio is always installed as `deveco-stable.db` (plus `-wal`/`-shm`)
 * — the DB name the stable release channel's CLI opens. A source DB of any
 * other name (a legacy untagged name, another channel tag, an internal build
 * tag) is renamed into it so the data stays visible. The CLI's `<db>.key`
 * credential key file (DPAPI blob on Windows, 0600 fallback file elsewhere)
 * rides with the trio and lands before the main DB: a key without its DB is
 * an inert orphan, while a DB without its key would strand every sealed
 * credential row behind a terminal skip.
 */
class InheritanceCopier(
    private val sourceRoot: Path,
    private val targetRoot: Path,
    private val sourceDbFile: Path?,
    private val expectSessions: Long,
    private val loginOnly: Boolean,
    private val abortCheck: () -> Boolean,
    private val deadlineMs: Long,
) {

    class CopyFailedException(val phase: Phase, message: String, cause: Throwable? = null) :
        IOException(message, cause) {
        enum class Phase { COPY, VALIDATE, MOVE }
    }

    data class CopyStats(val files: Int, val bytes: Long)

    private val stagingRoot: Path = targetRoot.resolve(STAGING_DIR)

    fun run(): CopyStats {
        Files.createDirectories(targetRoot)
        val plan = buildPlan()
        precheckDiskSpace(plan)
        deleteTree(stagingRoot)
        Files.createDirectories(stagingRoot)
        val stats = try {
            stageAll(plan)
            validateStagedDb()
            moveAll(plan)
            CopyStats(plan.size, plan.sumOf { sizeOf(sourcePath(it)) })
        } finally {
            deleteTree(stagingRoot)
        }
        return stats
    }

    // ---------- plan ----------

    /**
     * Relative file list, DB trio last. Tree roots are expanded at plan time so
     * the space precheck covers everything and the copy loop stays flat.
     */
    private fun buildPlan(): List<String> {
        val treeRoots = buildList {
            if (!loginOnly) {
                addAll(
                    listOf(
                        "data/storage",
                        "data/plans",
                        "data/specs",
                        "data/snapshot",
                        "data/analytics",
                    ),
                )
            }
            addAll(
                listOf(
                    "config/commands",
                    "config/skills",
                    "config/keys",
                    "config/projects",
                    "state/plugin",
                    "state/analytics",
                ),
            )
        }
        val singleFiles = buildList {
            if (!loginOnly) {
                add("data/trusted-paths.json")
            }
            // Credential stores ride along in BOTH modes: the login-only
            // fallback exists precisely because auth.json is present
            // (loadAccessTokenFromDisk reads the deveco OAuth entry from it);
            // mcp-auth.json is the same class of file.
            addAll(listOf("data/auth.json", "data/mcp-auth.json"))
            addAll(
                listOf(
                    "config/deveco.jsonc",
                    "config/deveco.json",
                    "config/token.dek",
                    "config/token.enc",
                    "config/codegenie-migration.json",
                    "state/kv.json",
                    "state/product-agreement.json",
                    // Account-scoped tool-improvement consent; the CLI gates
                    // improvement data on this file, not on kv.json.
                    "state/improvement-consent.json",
                    "state/improvement-consent.pending.json",
                ),
            )
        }
        val files = buildList {
            treeRoots.forEach { root -> expand(sourceRoot.resolve(root), root).let { addAll(it) } }
            singleFiles.forEach { rel -> if (Files.isRegularFile(sourceRoot.resolve(rel))) add(rel) }
            sourceDbFile?.let { db -> addAll(dbRelatives(db)) }
        }
        val dbEntries = sourceDbFile?.let { dbRelatives(it).toSet() } ?: emptySet()
        val mainDbEntry = sourceDbFile?.fileName?.toString()?.let { "data/$it" }
        // The trio moves after every other file, and the main DB lands LAST
        // within it (see class doc): a failure between the sidecar and main
        // moves leaves the target without a session-carrying DB, so the next
        // launch re-runs inheritance instead of stranding a partial history.
        return files.sortedWith { a, b ->
            val dbA = a in dbEntries
            val dbB = b in dbEntries
            when {
                dbA && !dbB -> 1
                !dbA && dbB -> -1
                a == mainDbEntry -> 1
                b == mainDbEntry -> -1
                else -> a.compareTo(b)
            }
        }.distinct()
    }

    private fun dbRelatives(db: Path): List<String> {
        val name = db.fileName?.toString() ?: return emptyList()
        return listOf(
            "data/$name",
            "data/$name-wal",
            "data/$name-shm",
            "data/$name.key",
        ).filter { Files.isRegularFile(sourceRoot.resolve(it)) }
    }

    private fun expand(dir: Path, prefix: String): List<String> {
        if (!Files.isDirectory(dir)) return emptyList()
        return try {
            Files.walk(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }.map { file ->
                    val relative = dir.relativize(file).toString().replace('\\', '/')
                    "$prefix/$relative"
                }.toList()
            }
        } catch (_: IOException) {
            emptyList()
        }
    }

    // ---------- stage / validate / move ----------

    private fun stageAll(plan: List<String>) {
        for (rel in plan) {
            checkAbortOrDeadline()
            val source = sourcePath(rel)
            val staged = stagingRoot.resolve(rel)
            Files.createDirectories(staged.parent)
            copyFile(source, staged)
        }
    }

    /**
     * A session DB torn by a concurrent writer (old IDE still running) usually
     * still opens — it just lost rows or refuses the query. Requiring the
     * expected session count here turns that into a clean DEFER instead of
     * silently inheriting truncated history. The staged DB keeps its source
     * name, which the source-discovery scan picks up.
     */
    private fun validateStagedDb() {
        if (sourceDbFile == null || expectSessions <= 0) return
        val sessions = SessionDataProbe().probeDb(stagingRoot.resolve("data"))?.sessions ?: 0
        if (sessions < expectSessions) {
            throw CopyFailedException(
                CopyFailedException.Phase.VALIDATE,
                "staged DB carries $sessions sessions, expected $expectSessions",
            )
        }
    }

    private fun moveAll(plan: List<String>) {
        for (rel in plan) {
            val staged = stagingRoot.resolve(rel)
            val target = targetPath(rel)
            try {
                Files.createDirectories(target.parent)
                try {
                    Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (e: IOException) {
                // Mid-move the target may be partially populated; Phase.MOVE
                // makes the caller treat it as uncertain, never retry-safe.
                throw CopyFailedException(CopyFailedException.Phase.MOVE, "cannot move $rel into place", e)
            }
        }
    }

    /**
     * Chunked copy: the abort flag and deadline are honored between buffer
     * writes so a waiter's timeout aborts within one 64KB chunk even mid-file,
     * never leaving a target the backend could spawn against.
     */
    private fun copyFile(source: Path, target: Path) {
        try {
            Files.newInputStream(source).use { input ->
                Files.newOutputStream(
                    target,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                ).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        if (abortCheck() || System.currentTimeMillis() > deadlineMs) {
                            throw CopyFailedException(
                                CopyFailedException.Phase.COPY,
                                "aborted or timed out copying $source",
                            )
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: IOException) {
            if (e is CopyFailedException) throw e
            // Windows sharing violation / unreadable source — transient, retry
            // after the user closes the old IDE.
            throw CopyFailedException(CopyFailedException.Phase.COPY, "cannot read $source", e)
        }
        copyPermissions(source, target)
    }

    /**
     * Streams create files with umask-default permissions; credential files
     * are 0600 at the source and must not widen at the target. Best effort —
     * a permission failure must never defer the whole inheritance.
     */
    private fun copyPermissions(source: Path, target: Path) {
        if (!POSIX_SUPPORTED) return
        try {
            Files.setPosixFilePermissions(target, Files.getPosixFilePermissions(source))
        } catch (_: IOException) {
        }
    }

    private fun precheckDiskSpace(plan: List<String>) {
        val total = plan.sumOf { sizeOf(sourcePath(it)) }
        val usable = try {
            Files.getFileStore(targetRoot).usableSpace
        } catch (_: IOException) {
            return
        }
        if (usable < total + SPACE_MARGIN_BYTES) {
            throw CopyFailedException(
                CopyFailedException.Phase.COPY,
                "insufficient disk space: need ${total + SPACE_MARGIN_BYTES}, have $usable",
            )
        }
    }

    private fun checkAbortOrDeadline() {
        if (abortCheck() || System.currentTimeMillis() > deadlineMs) {
            throw CopyFailedException(CopyFailedException.Phase.COPY, "aborted or timed out before copy")
        }
    }

    private fun sourcePath(rel: String): Path {
        // The winner's DB (and its wal/shm siblings) install under the
        // normalized target name; everything else keeps its relative path.
        val dbName = sourceDbFile?.fileName?.toString()
        if (dbName != null && rel == "data/$dbName") return sourceDbFile
        if (dbName != null) {
            for (suffix in listOf("-wal", "-shm")) {
                if (rel == "data/$dbName$suffix") return sourceDbFile.resolveSibling(dbName + suffix)
            }
        }
        return sourceRoot.resolve(rel)
    }

    private fun targetPath(rel: String): Path {
        val dbName = sourceDbFile?.fileName?.toString() ?: return targetRoot.resolve(rel)
        val renamed = when (rel) {
            "data/$dbName" -> "data/$TARGET_DB"
            "data/$dbName-wal" -> "data/$TARGET_DB-wal"
            "data/$dbName-shm" -> "data/$TARGET_DB-shm"
            "data/$dbName.key" -> "data/$TARGET_DB.key"
            else -> rel
        }
        return targetRoot.resolve(renamed)
    }

    private fun sizeOf(path: Path): Long = try {
        Files.size(path)
    } catch (_: IOException) {
        0
    }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        try {
            Files.walk(root).use { paths ->
                for (path in paths.sorted(Comparator.reverseOrder())) {
                    try {
                        Files.deleteIfExists(path)
                    } catch (_: IOException) {
                        // best effort: staging leftovers are re-cleaned on rerun
                    }
                }
            }
        } catch (_: IOException) {
        }
    }

    companion object {
        internal const val STAGING_DIR = ".inherit-staging"
        internal const val TARGET_DB = "deveco-stable.db"
        private val POSIX_SUPPORTED = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
        private const val BUFFER_BYTES = 64 * 1024
        private const val SPACE_MARGIN_BYTES = 100L * 1024 * 1024
    }
}
