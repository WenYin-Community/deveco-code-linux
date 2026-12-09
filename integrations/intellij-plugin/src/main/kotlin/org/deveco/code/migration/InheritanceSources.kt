package org.deveco.code.migration

import java.nio.file.Files
import java.nio.file.Path

/**
 * Discovers the sibling `DevEcoStudio*` roots that hold deveco-code data and
 * picks the inheritance source.
 *
 * Selection policy (agreed with PM):
 *  - candidates are STRICTLY OLDER versions than the running IDE — a newer or
 *    equal root is never a source: its DB may already carry a schema this
 *    plugin's CLI cannot open (forward-only migrations), and the direction of
 *    inheritance is always old → new;
 *  - only the stable channel's `deveco-stable.db` carries inheritable
 *    sessions (distribution has always been stable-channel): sessions in any
 *    other channel-tagged DB are a dev/test lineage, never a source;
 *  - roots without session data fall through (a version dir where the plugin
 *    was never used must not shadow older roots that hold history);
 *  - among data-carrying candidates the winner is the NEWEST VERSION with
 *    data (version-forward lookup: the source mirrors "the version the user
 *    upgraded from"). Session-activity recency intentionally does NOT
 *    outrank version order — a rollback user's older, fresher root stays
 *    disclosed instead of inherited — and only breaks ties.
 */
class InheritanceSources(
    private val vendorRoot: Path,
    private val currentVersionName: String?,
    private val dataProbe: SessionDataProbe = SessionDataProbe(),
) {

    data class Selection(
        /** Newest data-carrying strictly-older version root, or null when none exists. */
        val winner: Candidate?,
        /** Other data-carrying roots, newest version first — disclosed, never merged (phase 2). */
        val runnersUp: List<Candidate>,
        /** True when [winner] was picked among login-only roots (no sessions anywhere). */
        val loginOnly: Boolean,
        /** All roots carrying anything inheritable (sessions or login). */
        val allCandidates: List<Candidate>,
    ) {
        val hasCandidate: Boolean get() = allCandidates.isNotEmpty()
    }

    data class Candidate(
        val version: String,
        val root: Path,
        val sessions: Long,
        /** Recency signal: session time_updated (epoch millis) or file mtime. */
        val lastActivity: Long,
        val dbFile: Path?,
        val authFile: Path?,
    ) {
        val storageRoot: Path get() = root.resolve("deveco-code").resolve("v1")
    }

    fun select(): Selection {
        if (currentVersionName == null) return Selection(null, emptyList(), false, emptyList())
        val roots = listVersionRoots(currentVersionName)
        val candidates = roots.mapNotNull { probeCandidate(it) }
        val dataCarrying = candidates.filter { it.sessions > 0 }
        if (dataCarrying.isNotEmpty()) {
            // Version-forward lookup: the newest data-carrying version wins;
            // activity only breaks ties (degenerate — version dirs are unique).
            val ranked = dataCarrying.sortedWith(versionFirst)
            return Selection(ranked.first(), ranked.drop(1), loginOnly = false, allCandidates = candidates)
        }
        // No sessions anywhere: fall back to login/config inheritance from the
        // newest version root so the user at least stays signed in.
        val ranked = candidates.sortedWith(versionFirst)
        return Selection(ranked.firstOrNull(), emptyList(), loginOnly = ranked.isNotEmpty(), allCandidates = candidates)
    }

    /** Newest version first (version-forward lookup); activity only breaks the degenerate tie. */
    private val versionFirst = Comparator<Candidate> { a, b ->
        val byVersion = compareVersions(b.version, a.version)
        if (byVersion != 0) byVersion else b.lastActivity.compareTo(a.lastActivity)
    }

    private fun listVersionRoots(current: String): List<Pair<String, Path>> {
        if (!Files.isDirectory(vendorRoot)) return emptyList()
        val entries = try {
            Files.list(vendorRoot).use { stream -> stream.filter(Files::isDirectory).toList() }
        } catch (_: java.io.IOException) {
            return emptyList()
        }
        return entries
            .mapNotNull { dir ->
                val name = dir.fileName?.toString() ?: return@mapNotNull null
                if (!name.startsWith("DevEcoStudio")) return@mapNotNull null
                val version = name.removePrefix("DevEcoStudio")
                if (version.isEmpty()) return@mapNotNull null
                version to dir
            }
            .filter { (version, _) -> isStrictlyOlder(version, current) }
    }

    private fun probeCandidate(pair: Pair<String, Path>): Candidate? {
        val (version, dir) = pair
        val storageRoot = dir.resolve("deveco-code").resolve("v1")
        val dataDir = storageRoot.resolve("data")
        val hasDataDir = Files.isDirectory(dataDir)
        val authFile = storageRoot.resolve("data/auth.json")
        val hasAuth = Files.isRegularFile(authFile)
        if (!hasDataDir && !hasAuth) return null

        val dbProbe = dataProbe.probeDb(dataDir, stableOnly = true)
        val v1Sessions = dataProbe.countV1Sessions(dataDir)
        val sessions = (dbProbe?.sessions ?: 0) + v1Sessions
        // DB time_updated is the authoritative recency signal; file mtimes are
        // the degraded fallback for roots the query cannot serve (unreadable
        // DB, or a pre-V2 root whose sessions are storage JSONs, not rows).
        val fallbackActivity = dataProbe.maxFileActivity(
            dbProbe?.dbFile,
            authFile,
            if (v1Sessions > 0) dataDir.resolve("storage").resolve("session") else null,
        )
        val lastActivity = dbProbe?.lastActivity?.takeIf { it > 0 } ?: fallbackActivity
        if (sessions == 0L && !hasAuth) return null
        return Candidate(
            version = version,
            root = dir,
            sessions = sessions,
            lastActivity = lastActivity,
            dbFile = dbProbe?.dbFile,
            authFile = authFile.takeIf { hasAuth },
        )
    }

    companion object {
        /** "26.1.1" → [26, 1, 1]; "6.1" → [6, 1]. Non-numeric segments are dropped. */
        internal fun versionValue(version: String): List<Int> =
            Regex("\\d+").findAll(version).map { it.value.toInt() }.toList()

        /** Component-wise numeric compare, positive when [a] is newer; a shorter prefix counts as older (26.1 < 26.1.0). */
        internal fun compareVersions(a: String, b: String): Int {
            val x = versionValue(a)
            val y = versionValue(b)
            val n = minOf(x.size, y.size)
            for (i in 0 until n) {
                val c = x[i].compareTo(y[i])
                if (c != 0) return c
            }
            return x.size.compareTo(y.size)
        }

        /** [candidate] is a strictly older version than [current]; non-numeric names never qualify. */
        internal fun isStrictlyOlder(candidate: String, current: String): Boolean {
            if (versionValue(candidate).isEmpty() || versionValue(current).isEmpty()) return false
            return compareVersions(candidate, current) < 0
        }
    }
}

/**
 * Read-only SQLite probes shared by source scanning and the target-empty
 * guard. Opens through `org.sqlite.JDBC.createConnection` directly —
 * DriverManager only ServiceLoader-scans the system classpath and throws
 * "No suitable driver" inside the plugin classloader (verified in
 * [MigrationDetector.readMcpRows] against a real install).
 */
class SessionDataProbe {

    data class DbProbe(val dbFile: Path, val sessions: Long, val lastActivity: Long)

    /**
     * Newest DB with data in [dataDir], or null. [stableOnly] restricts the
     * scan to `deveco-stable.db` — source lineage: distribution has always
     * been the stable channel, so sessions in any other channel-tagged DB
     * are dev/test data and never an inheritance source. The target guard
     * keeps the full `deveco*.db` glob: any channel's DB with sessions means
     * the target is occupied.
     */
    fun probeDb(dataDir: Path, stableOnly: Boolean = false): DbProbe? {
        if (!Files.isDirectory(dataDir)) return null
        val dbs = try {
            Files.list(dataDir).use { stream ->
                stream.filter { file ->
                    val name = file.fileName?.toString() ?: ""
                    name.startsWith("deveco") && name.endsWith(".db") &&
                        (!stableOnly || name == InheritanceCopier.TARGET_DB) &&
                        Files.isRegularFile(file)
                }.toList()
            }
        } catch (_: java.io.IOException) {
            return null
        }
        return dbs
            .mapNotNull { file ->
                DbProbe(file, sessions = countSessions(file), lastActivity = maxSessionUpdated(file))
            }
            .sortedWith(compareByDescending<DbProbe> { it.lastActivity }.thenByDescending { it.sessions })
            .firstOrNull { it.sessions > 0 || it.lastActivity > 0 }
    }

    /**
     * Target-side guard: whether [dataDir] already carries real user data.
     * Session presence is the criterion — a DB created but never used does
     * not block inheritance, while `kv.json`-style plugin state does not count.
     */
    fun hasSessions(dataDir: Path): Boolean {
        if (countV1Sessions(dataDir) > 0) return true
        return probeDb(dataDir)?.let { it.sessions > 0 } ?: false
    }

    fun countV1Sessions(dataDir: Path): Long {
        val sessionDir = dataDir.resolve("storage").resolve("session")
        if (!Files.isDirectory(sessionDir)) return 0
        return try {
            Files.walk(sessionDir).use { stream ->
                stream.filter {
                    Files.isRegularFile(it) &&
                        it.fileName?.toString()?.endsWith(".json") == true
                }.count()
            }
        } catch (_: java.io.IOException) {
            0
        }
    }

    fun maxFileActivity(dbFile: Path?, authFile: Path?, v1SessionDir: Path? = null): Long {
        val files = buildList {
            dbFile?.let { add(it) }
            dbFile?.let { add(it.resolveSibling(it.fileName.toString() + "-wal")) }
            authFile?.let { add(it) }
            v1SessionDir?.let { add(it) }
        }
        return files.maxOfOrNull { file ->
            try {
                Files.getLastModifiedTime(file).toMillis()
            } catch (_: java.io.IOException) {
                0
            }
        } ?: 0
    }

    private fun countSessions(dbFile: Path): Long = query(dbFile, "SELECT COUNT(*) FROM session") { it.getLong(1) } ?: 0

    private fun maxSessionUpdated(dbFile: Path): Long = query(dbFile, "SELECT MAX(time_updated) FROM session") { rs ->
        // V2 writes epoch millis; anything non-numeric degrades to 0 so the
        // file-mtime fallback decides recency instead of a bogus string.
        rs.getString(1)?.toLongOrNull() ?: 0
    } ?: 0

    private fun <T> query(dbFile: Path, sql: String, read: (java.sql.ResultSet) -> T): T? = try {
        val url = "jdbc:sqlite:${dbFile.toUri()}?mode=ro"
        org.sqlite.JDBC.createConnection(url, java.util.Properties()).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    if (rs.next()) read(rs) else null
                }
            }
        }
    } catch (_: Exception) {
        // Read-only open on a WAL mid-write or a foreign-schema DB: treat as
        // no signal (the mtime fallback covers recency; unreadable = data-less
        // for selection, mirroring the fail-soft detector principle).
        null
    }
}
